package com.awd.teledrive.ui.screens.transfers

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.awd.teledrive.R
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.data.repository.MoveCopyJob
import com.awd.teledrive.data.repository.TransferRepository
import com.awd.teledrive.ui.theme.TeledriveTheme
import kotlin.math.log10
import kotlin.math.pow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersScreen(
    onBack: () -> Unit,
    viewModel: TransfersViewModel = hiltViewModel()
) {
    val visibleTransfers by viewModel.visibleTransfers.collectAsState()
    val pausedMoves by viewModel.pausedMoves.collectAsState()
    val activeBackgroundOps by viewModel.activeBackgroundOps.collectAsState()

    TransfersContent(
        transfers = visibleTransfers,
        pausedMoves = pausedMoves,
        activeBackgroundOps = activeBackgroundOps,
        onBack = onBack,
        onCancelTransfer = viewModel::cancelTransfer,
        onRemoveTransfer = viewModel::removeTransfer,
        onCancelAllUploads = viewModel::cancelAllUploads,
        onClearCompleted = viewModel::clearCompleted,
        onResumePausedJob = viewModel::resumePausedJob,
        onDiscardPausedJob = viewModel::discardPausedJob,
        onDismissPausedJob = viewModel::dismissPausedJob,
        onCancelBackgroundOp = viewModel::cancelBackgroundOp
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersContent(
    transfers: List<TransferInfo>,
    pausedMoves: List<MoveCopyJob> = emptyList(),
    activeBackgroundOps: List<TransferRepository.BackgroundOpProgress> = emptyList(),
    onBack: () -> Unit,
    onCancelTransfer: (String) -> Unit,
    onRemoveTransfer: (String) -> Unit,
    onCancelAllUploads: () -> Unit = {},
    onClearCompleted: () -> Unit,
    onResumePausedJob: (String) -> Unit = {},
    onDiscardPausedJob: (String) -> Unit = {},
    onDismissPausedJob: (String) -> Unit = {},
    onCancelBackgroundOp: (String) -> Unit = {}
) {
    var filter by rememberSaveable { mutableStateOf(TransferFilter.ALL) }
    val visibleTransfers = remember(transfers, filter) {
        when (filter) {
            TransferFilter.ALL -> transfers
            TransferFilter.UPLOADS -> transfers.filterNot { it.isDownload }
            TransferFilter.DOWNLOADS -> transfers.filter { it.isDownload }
        }
    }
    val hasFinished = remember(transfers) { transfers.any { it.isFinished() } }
    val hasActiveUploads = remember(transfers) { transfers.any { !it.isDownload && !it.isFinished() } }
    val showJobCards = filter == TransferFilter.ALL && (pausedMoves.isNotEmpty() || activeBackgroundOps.isNotEmpty())

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.transfers), style = MaterialTheme.typography.headlineSmall) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("transfers_back_button")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.transfer_go_back))
                    }
                },
                actions = {
                    if (hasActiveUploads) {
                        TextButton(
                            onClick = onCancelAllUploads,
                            modifier = Modifier.testTag("transfers_cancel_all_uploads_button")
                        ) {
                            Text(
                                text = stringResource(R.string.cancel_all),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    IconButton(
                        onClick = onClearCompleted,
                        enabled = hasFinished,
                        modifier = Modifier.testTag("transfers_clear_finished_button")
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = stringResource(R.string.transfer_clear_finished))
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            androidx.compose.foundation.lazy.LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(TransferFilter.entries, key = { it.name }) { option ->
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text(stringResource(option.label)) }
                    )
                }
            }

            if (visibleTransfers.isEmpty() && !showJobCards) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Icon(
                            Icons.Default.SwapVert,
                            contentDescription = null,
                            modifier = Modifier.padding(18.dp).size(32.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(stringResource(R.string.transfer_empty), style = MaterialTheme.typography.titleMedium)
                }
            } else {
                val animateItems = (visibleTransfers.size + pausedMoves.size + activeBackgroundOps.size) <= 100
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (showJobCards) {
                        items(pausedMoves, key = { "paused_${it.jobId}" }, contentType = { "paused_job" }) { job ->
                            PausedMoveCopyRecoveryCard(
                                job = job,
                                onResume = { onResumePausedJob(job.jobId) },
                                onDiscard = { onDiscardPausedJob(job.jobId) },
                                onDismiss = { onDismissPausedJob(job.jobId) },
                                modifier = if (animateItems) Modifier.animateItem() else Modifier
                            )
                        }
                        items(activeBackgroundOps, key = { "bg_${it.opId}" }, contentType = { "bg_op" }) { op ->
                            ActiveMoveCopyJobCard(
                                op = op,
                                onCancel = { onCancelBackgroundOp(op.opId) },
                                modifier = if (animateItems) Modifier.animateItem() else Modifier
                            )
                        }
                    }
                    items(visibleTransfers, key = { it.remoteUniqueId }, contentType = { "transfer" }) { transfer ->
                        TransferCard(
                            transfer = transfer,
                            onCancel = onCancelTransfer,
                            onRemove = onRemoveTransfer,
                            modifier = if (animateItems) Modifier.animateItem() else Modifier
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PausedMoveCopyRecoveryCard(
    job: MoveCopyJob,
    onResume: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val verb = if (job.isCopy) "Copy paused" else "Move paused"
    val completedCount = job.displayCompletedCount
    val pct = job.fileCountPercentage
    val progress = when {
        job.isComplete && job.skippedCount == 0 && job.doneCount == job.totalCount -> 1f
        job.totalCount > 0 -> (completedCount.toFloat() / job.totalCount.toFloat()).coerceIn(0f, 0.99f)
        else -> 0f
    }
    var remainingFloodSec by remember(job.jobId, job.floodUntilMs) {
        mutableIntStateOf(
            if (job.floodUntilMs > 0L) {
                ((job.floodUntilMs - System.currentTimeMillis() + 999L) / 1_000L).toInt().coerceAtLeast(0)
            } else 0
        )
    }
    LaunchedEffect(job.jobId, job.floodUntilMs) {
        if (job.floodUntilMs <= 0L) {
            remainingFloodSec = 0
            return@LaunchedEffect
        }
        while (true) {
            val rem = ((job.floodUntilMs - System.currentTimeMillis() + 999L) / 1_000L).toInt().coerceAtLeast(0)
            remainingFloodSec = rem
            if (rem <= 0) break
            kotlinx.coroutines.delay(1_000L)
        }
    }
    val bytesSubtitle = if (job.totalBytes > 0L) {
        val doneText = android.text.format.Formatter.formatShortFileSize(context, job.displayDoneBytes)
        val totalText = android.text.format.Formatter.formatShortFileSize(context, job.totalBytes)
        "$doneText / $totalText"
    } else ""
    val reasonText = when {
        remainingFloodSec > 0 -> {
            val waitLabel = com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(remainingFloodSec)
            "${stringResource(R.string.bg_op_waiting_flood_formatted, waitLabel)} Already-copied files are safe at the destination."
        }
        job.pauseReason.isNotBlank() -> job.pauseReason
        else -> "Interrupted before completion. Already-copied files are safe at the destination."
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("paused_job_card_${job.jobId}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.PauseCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiary
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$verb · ${job.destLabel}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Text(
                        text = "$completedCount / ${job.totalCount} · $pct% · ${job.remainingCount} remaining" +
                            (if (job.skippedCount > 0) " · ${job.skippedCount} skipped" else "") +
                            (if (bytesSubtitle.isNotEmpty()) " · $bytesSubtitle" else ""),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("paused_job_dismiss_${job.jobId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss paused job card",
                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = reasonText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
            )
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 12.dp)
                    .clip(RoundedCornerShape(50))
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                OutlinedButton(
                    onClick = onDiscard,
                    modifier = Modifier.testTag("paused_job_discard_${job.jobId}")
                ) {
                    Text("Discard")
                }
                Button(
                    onClick = onResume,
                    enabled = remainingFloodSec <= 0,
                    modifier = Modifier.testTag("paused_job_resume_${job.jobId}")
                ) {
                    val resumeLabel = if (remainingFloodSec > 0) {
                        "Wait ${com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(remainingFloodSec)}"
                    } else {
                        "Resume"
                    }
                    Text(resumeLabel)
                }
            }
        }
    }
}

@Composable
private fun ActiveMoveCopyJobCard(
    op: TransferRepository.BackgroundOpProgress,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val isCopy = op.kind == TransferRepository.BackgroundOpKind.COPY
    val isPreparing = op.phase == com.awd.teledrive.data.repository.OperationPhase.PREPARING
    val pct = op.percentage
    val statusLine = buildString {
        when {
            isPreparing -> {
                append(if (isCopy) "Preparing copy…" else "Preparing move…")
                if (op.preparingScannedCount > 0) append(" (${op.preparingScannedCount} files)")
            }
            op.phase == com.awd.teledrive.data.repository.OperationPhase.CANCELLED -> {
                append(if (isCopy) "Copy cancelled" else "Move cancelled")
                append(" · ${op.completed}/${op.total}")
            }
            op.phase == com.awd.teledrive.data.repository.OperationPhase.FAILED -> {
                append(if (isCopy) "Copy failed" else "Move failed")
                append(" · ${op.completed}/${op.total}")
            }
            op.isTerminal -> {
                append(if (isCopy) "Copied" else "Moved")
                append(" ${op.completed}/${op.total} · $pct%")
            }
            else -> {
                append(if (isCopy) "Copying" else "Moving")
                if (op.isIndeterminate) {
                    append(" ${op.completed}/${op.total}")
                } else {
                    append(" ${op.completed}/${op.total} · $pct%")
                }
            }
        }
        if (!isPreparing && !op.isTerminal && !op.waitingForNetwork && op.waitingFloodSec <= 0 && op.waitingCoolDownSec <= 0) {
            if (op.itemsPerSec >= 0.05f) {
                append(String.format(java.util.Locale.US, " · %.1f/s", op.itemsPerSec))
            }
            if (op.etaSeconds > 0) {
                val m = op.etaSeconds / 60
                val s = op.etaSeconds % 60
                append(if (m > 0) " · ETA ${m}m ${s}s" else " · ETA ${s}s")
            }
        }
        if (op.failedCount > 0) append(" · ${op.failedCount} failed")
        if (op.cancelledCount > 0) append(" · ${op.cancelledCount} cancelled")
        if (op.skippedCount > 0) append(" · ${op.skippedCount} skipped")
    }
    val bytesPart = if (!isPreparing && op.totalBytes > 0L) {
        val doneText = android.text.format.Formatter.formatShortFileSize(context, op.completedBytes)
        val totalText = android.text.format.Formatter.formatShortFileSize(context, op.totalBytes)
        "$doneText / $totalText"
    } else ""
    val detailLine = when {
        isPreparing -> if (op.destLabel.isNotBlank()) "To ${op.destLabel}" else stringResource(R.string.progress_calculating_size)
        op.waitingForNetwork -> stringResource(R.string.bg_op_waiting_network)
        op.waitingFloodSec > 0 -> stringResource(
            R.string.bg_op_waiting_flood_formatted,
            com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(op.waitingFloodSec)
        )
        op.waitingCoolDownSec > 0 -> stringResource(
            R.string.bg_op_cooling_down,
            com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(op.waitingCoolDownSec)
        )
        op.waitingTelegramPacing -> stringResource(R.string.bg_op_waiting_telegram)
        bytesPart.isNotEmpty() && op.currentFileName.isNotBlank() && !op.isTerminal -> "$bytesPart · ${op.currentFileName}"
        bytesPart.isNotEmpty() -> bytesPart
        op.currentFileName.isNotBlank() && !op.isTerminal -> op.currentFileName
        op.destLabel.isNotBlank() -> "To ${op.destLabel}"
        else -> stringResource(R.string.bg_op_background_subtitle)
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("active_move_copy_card_${op.opId}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isCopy) Icons.Default.ContentCopy else Icons.AutoMirrored.Filled.DriveFileMove,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (op.isIndeterminate || isPreparing) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(50))
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { op.progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(50))
                    )
                }
            }
            if (!op.isTerminal && !isPreparing) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("active_move_copy_cancel_${op.opId}")
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                }
            }
        }
    }
}

private enum class TransferFilter(val label: Int) {
    ALL(R.string.filter_all),
    UPLOADS(R.string.transfer_uploads),
    DOWNLOADS(R.string.transfer_downloads)
}

private fun TransferInfo.isFailed(): Boolean =
    status.startsWith(TransferRepository.Status.FAILED) || status.startsWith("Gagal")

private fun TransferInfo.isFinished(): Boolean = when (status) {
    TransferRepository.Status.COMPLETED, TransferRepository.Status.CANCELLED, "Selesai", "Dibatalkan" -> true
    else -> isFailed()
}

@Composable
private fun TransferCard(
    transfer: TransferInfo,
    onCancel: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val status = TransferRepository.Status
    val isFailed = transfer.isFailed()
    val isTerminal = transfer.isFinished()

    val animatedProgress by animateFloatAsState(
        targetValue = transfer.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 300),
        label = "transfer_progress"
    )

    val sizeText = if (transfer.totalSize > 0) {
        "${formatSize(transfer.downloadedSize)} / ${formatSize(transfer.totalSize)}"
    } else {
        formatSize(transfer.downloadedSize)
    }
    val statusText = when (transfer.status) {
        status.QUEUED -> stringResource(R.string.status_queued)
        TransfersViewModel.STATUS_PREPARING -> stringResource(R.string.incoming_phase_preparing)
        TransfersViewModel.STATUS_ENCRYPTING -> stringResource(R.string.incoming_phase_locking)
        status.DOWNLOADING -> stringResource(R.string.downloading_file, "")
        status.UPLOADING -> stringResource(R.string.uploading_file, "")
        status.COMPLETED -> stringResource(R.string.completed)
        status.CANCELLED, "Dibatalkan" -> stringResource(R.string.transfer_cancelled)
        else -> transfer.status
    }
    val isPreTransferIndeterminate = !isTerminal && transfer.progress <= 0f && (
        transfer.status == status.QUEUED ||
            transfer.status == TransfersViewModel.STATUS_PREPARING ||
            transfer.status == TransfersViewModel.STATUS_ENCRYPTING ||
            transfer.status.startsWith("Waiting", ignoreCase = true)
        )

    val details = when {
        isTerminal || isPreTransferIndeterminate -> "$statusText · $sizeText"
        else -> "$statusText · $sizeText · ${(transfer.progress.coerceIn(0f, 1f) * 100).toInt()}%"
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("transfer_card_${transfer.remoteUniqueId}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = if (isFailed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (transfer.isDownload) Icons.Default.Download else Icons.Default.Upload,
                        contentDescription = null,
                        tint = if (isFailed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    transfer.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    details,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!isTerminal) {
                    if (isPreTransferIndeterminate) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .clip(RoundedCornerShape(50))
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .clip(RoundedCornerShape(50))
                        )
                    }
                }
            }
            if (!isTerminal) {
                IconButton(
                    onClick = { onCancel(transfer.remoteUniqueId) },
                    modifier = Modifier.testTag("transfer_cancel_${transfer.remoteUniqueId}")
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                }
            } else {
                IconButton(
                    onClick = { onRemove(transfer.remoteUniqueId) },
                    modifier = Modifier.testTag("transfer_remove_${transfer.remoteUniqueId}")
                ) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.delete), tint = MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun TransfersPreview() {
    TeledriveTheme {
        TransfersContent(
            transfers = listOf(
                TransferInfo(1, "unique_id_1", "Large_Movie.mkv", 0.45f, true, "Transferring")
            ),
            onBack = {},
            onCancelTransfer = {},
            onRemoveTransfer = {},
            onClearCompleted = {}
        )
    }
}

private fun formatSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (log10(size.toDouble()) / log10(1000.0)).toInt().coerceIn(0, units.lastIndex)
    return String.format(java.util.Locale.getDefault(), "%.1f %s", size / 1000.0.pow(digitGroups.toDouble()), units[digitGroups])
}
