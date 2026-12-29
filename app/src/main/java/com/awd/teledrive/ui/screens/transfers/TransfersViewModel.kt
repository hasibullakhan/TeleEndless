package com.awd.teledrive.ui.screens.transfers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.data.repository.AuthRepository
import com.awd.teledrive.data.repository.DriveRepository
import com.awd.teledrive.data.repository.HomeIncomingPhase
import com.awd.teledrive.data.repository.IncomingUploadMatcher
import com.awd.teledrive.data.repository.MoveCopyJob
import com.awd.teledrive.data.repository.TransferRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class TransfersViewModel @Inject constructor(
    private val transferRepository: TransferRepository,
    private val driveRepository: DriveRepository,
    authRepository: AuthRepository
) : ViewModel() {
    val transfers: StateFlow<Map<String, TransferInfo>> = transferRepository.transfers

    /**
     * Combined, deduplicated transfer list for [TransfersScreen]: includes active/queued/completed
     * [TransferRepository] items PLUS pre-enqueue Home incoming uploads (Waiting / Preparing /
     * Encrypting) that have not yet bound a transfer row, ordered by user selection order.
     */
    val visibleTransfers: StateFlow<List<TransferInfo>> = combine(
        transferRepository.transfers,
        driveRepository.homeIncomingUploads,
        authRepository.activeSlotId
    ) { transferMap, incomingList, rawSlot ->
        val activeSlot = rawSlot.ifBlank { "default" }
        val aliases = transferRepository.migrationAliasesSnapshot()
        val unboundIncoming = IncomingUploadMatcher.unboundActiveForTransfers(
            incoming = incomingList,
            activeSlot = activeSlot,
            existingTransferKeys = transferMap.keys,
            aliases = aliases
        )

        val projectedIncoming = unboundIncoming.map { item ->
            val projectedStatus = when (item.phase) {
                HomeIncomingPhase.PREPARING -> STATUS_PREPARING
                HomeIncomingPhase.LOCKING -> STATUS_ENCRYPTING
                HomeIncomingPhase.CONFIRMING -> STATUS_CONFIRMING
                HomeIncomingPhase.UPLOADING -> TransferRepository.Status.UPLOADING
                else -> item.statusDetail?.takeIf { it.isNotBlank() } ?: TransferRepository.Status.QUEUED
            }
            val uploadedBytes = if (item.totalSize > 0L) {
                (item.totalSize * item.progress.coerceIn(0f, 1f)).toLong()
            } else 0L
            IndexedTransfer(
                info = TransferInfo(
                    fileId = 0,
                    remoteUniqueId = IncomingUploadMatcher.incomingTransferKey(item.id),
                    fileName = item.fileName,
                    progress = item.progress,
                    isDownload = false,
                    status = projectedStatus,
                    totalSize = item.totalSize,
                    downloadedSize = uploadedBytes,
                    localPath = item.retryFilePath
                ),
                selectionOrder = item.selectionOrder,
                isIncoming = true
            )
        }

        val boundTransfers = transferMap.values.map { info ->
            IndexedTransfer(
                info = info,
                selectionOrder = transferRepository.selectionOrderFor(info.remoteUniqueId),
                isIncoming = false
            )
        }

        val combined = boundTransfers + projectedIncoming
        // Keep active uploads in user selection order (monotonic ascending); non-ordered rows keep
        // their natural relative order.
        combined.sortedWith(
            compareBy<IndexedTransfer> { entry ->
                val finished = entry.info.status == TransferRepository.Status.COMPLETED ||
                    entry.info.status == TransferRepository.Status.CANCELLED ||
                    entry.info.status.startsWith(TransferRepository.Status.FAILED)
                if (finished) 1 else 0
            }.thenBy { entry ->
                if (entry.selectionOrder > 0L) entry.selectionOrder else Long.MAX_VALUE
            }
        ).map { it.info }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pausedMoves: StateFlow<List<MoveCopyJob>> = driveRepository.pausedMoves

    val activeBackgroundOps: StateFlow<List<TransferRepository.BackgroundOpProgress>> = combine(
        transferRepository.backgroundOps,
        authRepository.activeSlotId
    ) { ops, rawSlot ->
        val activeSlot = rawSlot.ifBlank { "default" }
        ops.values
            .filter {
                it.slot.ifBlank { "default" } == activeSlot &&
                    (it.kind == TransferRepository.BackgroundOpKind.MOVE ||
                        it.kind == TransferRepository.BackgroundOpKind.COPY)
            }
            .sortedBy { it.startedAtMs }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun cancelTransfer(uniqueId: String) {
        val incomingId = IncomingUploadMatcher.parseIncomingTransferKey(uniqueId)
        if (incomingId != null) {
            driveRepository.cancelHomeIncomingUpload(incomingId)
        } else {
            transferRepository.cancelTransfer(uniqueId)
        }
    }

    fun removeTransfer(uniqueId: String) {
        val incomingId = IncomingUploadMatcher.parseIncomingTransferKey(uniqueId)
        if (incomingId != null) {
            driveRepository.removeHomeIncomingUpload(incomingId)
        } else {
            transferRepository.removeTransfer(uniqueId)
        }
    }

    fun cancelAllUploads() {
        transferRepository.cancelAllUploads()
        driveRepository.cancelAllHomeUploads()
    }

    fun clearCompleted() {
        transferRepository.clearCompleted()
    }

    fun resumePausedJob(jobId: String) {
        driveRepository.decidePausedJob(jobId, resume = true)
    }

    fun discardPausedJob(jobId: String) {
        driveRepository.decidePausedJob(jobId, resume = false)
    }

    fun dismissPausedJob(jobId: String) {
        driveRepository.dismissPausedJobNotice(jobId)
    }

    fun cancelBackgroundOp(opId: String) {
        transferRepository.cancelBackgroundOp(opId)
    }

    private data class IndexedTransfer(
        val info: TransferInfo,
        val selectionOrder: Long,
        val isIncoming: Boolean
    )

    companion object {
        const val STATUS_PREPARING = "Preparing"
        const val STATUS_ENCRYPTING = "Encrypting"
        const val STATUS_CONFIRMING = "Confirming"
    }
}
