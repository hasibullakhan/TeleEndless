package com.awd.teledrive.ui.screens.starred

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.data.repository.DriveRepository
import com.awd.teledrive.data.repository.ShareRepository
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import javax.inject.Inject

@HiltViewModel
class StarredViewModel @Inject constructor(
    private val driveRepository: DriveRepository,
    private val shareRepository: ShareRepository,
    private val secureSessionManager: SecureSessionManager,
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) : ViewModel() {

    private val isSecureModeActive = secureSessionManager.decryptedPassword.map { it != null }

    val starredItems: StateFlow<List<DriveItem>> = combine(
        driveRepository.getStarredItems(),
        isSecureModeActive
    ) { items: List<DriveItem>, secureActive: Boolean ->
        items.filter { item ->
            when (item) {
                is DriveItem.File -> secureActive || !item.isEncrypted
                is DriveItem.Folder -> secureActive || !item.isSecure
            }
        }
    }.retryWhen { error, attempt ->
        if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
        com.awd.teledrive.core.CrashLog.record("starred_vm_flow failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
        if (attempt >= com.awd.teledrive.data.repository.VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
        kotlinx.coroutines.delay(com.awd.teledrive.data.repository.VerificationPolicy.flowRetryBackoffMs(attempt))
        true
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isGridView = MutableStateFlow(false)
    val isGridView = _isGridView.asStateFlow()

    fun toggleViewMode() {
        _isGridView.value = !_isGridView.value
    }

    fun toggleStarred(item: DriveItem) {
        viewModelScope.launch {
            driveRepository.toggleStarred(item)
        }
    }

    fun deleteItems(items: List<DriveItem>) {
        viewModelScope.launch {
            driveRepository.moveToTrash(items)
        }
    }

    fun downloadFile(messageId: Long, chatId: Long, fileName: String) {
        viewModelScope.launch {
            driveRepository.downloadFile(messageId, chatId, fileName)
        }
    }

    fun downloadFiles(files: List<DriveItem.File>) {
        driveRepository.downloadFiles(files)
    }

    fun downloadFolderContents(folder: DriveItem.Folder) {
        viewModelScope.launch {
            driveRepository.downloadFolderContents(folder)
        }
    }

    fun getFolderInviteLink(chatId: Long, callback: (String?) -> Unit) {
        shareRepository.getFolderInviteLink(chatId, callback)
    }

    fun getFolderMembers(chatId: Long, callback: (List<TdApi.User>) -> Unit) {
        shareRepository.getChatMembers(chatId, callback)
    }

    /** Forwards exactly the file that was tapped, from its own chat (message ids repeat across chats). */
    fun shareFileToPhone(phoneNumber: String, file: DriveItem.File, onResult: (Boolean, String?) -> Unit) {
        if (file.splitGroupId != null || file.totalParts > 1) {
            onResult(false, context.getString(com.awd.teledrive.R.string.share_split_file_unsupported))
            return
        }
        if (!file.isEncrypted && file.size == 0L) {
            onResult(false, context.getString(com.awd.teledrive.R.string.share_empty_file_telegram_unsupported))
            return
        }
        val chatId = file.parentChatId.takeIf { it != 0L } ?: driveRepository.getSavedMessagesChatId()
        if (chatId == 0L) { onResult(false, "Chat not found"); return }
        shareRepository.shareFileToPhone(phoneNumber, file.id, chatId, onResult)
    }
}
