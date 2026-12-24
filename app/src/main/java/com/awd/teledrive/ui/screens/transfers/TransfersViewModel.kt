package com.awd.teledrive.ui.screens.transfers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.data.repository.AuthRepository
import com.awd.teledrive.data.repository.DriveRepository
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
        transferRepository.cancelTransfer(uniqueId)
    }

    fun removeTransfer(uniqueId: String) {
        transferRepository.removeTransfer(uniqueId)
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
}
