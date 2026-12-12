package com.awd.teledrive.ui.screens.preview

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.R
import com.awd.teledrive.data.repository.DriveRepository
import com.awd.teledrive.data.repository.TransferRepository
import com.awd.teledrive.data.secure.EncryptionManager
import com.awd.teledrive.data.secure.MasterPasswordService
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class PreviewViewModel @Inject constructor(
    private val driveRepository: DriveRepository,
    private val encryptionManager: EncryptionManager,
    private val driveKeyRing: com.awd.teledrive.data.secure.DriveKeyRing,
    private val masterPasswordService: MasterPasswordService,
    private val secureSessionManager: SecureSessionManager,
    private val transferRepository: TransferRepository,
    private val galleryRepository: com.awd.teledrive.gallery.GalleryRepository,
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context
) : ViewModel() {
    private val chatId: Long = savedStateHandle.get<Long>("chatId") ?: 0L
    private val initialFileId: Long = savedStateHandle.get<Long>("fileId") ?: 0L
    private val isMediaOnly: Boolean = savedStateHandle.get<Boolean>("isMediaOnly") ?: false
    private val virtualParentId: String = savedStateHandle.get<String>("virtualParentId") ?: "0"

    /** Opened from the Gallery tab: Gallery backups only, in capture order, without Drive actions. */
    val isGalleryMode: Boolean = isMediaOnly

    val items: StateFlow<List<DriveItem.File>> = (if (isMediaOnly) {
        galleryRepository.gridRows.map { rows ->
            val zone = java.util.TimeZone.getDefault()
            val info = { r: com.awd.teledrive.gallery.data.GalleryGridRow -> com.awd.teledrive.ui.screens.gallery.GalleryViewModel.timelineInfo(r) }
            // Split backups are opened through "Save to phone" (they must be joined first).
            val single = rows.filter { it.partCount <= 1 }
            com.awd.teledrive.gallery.GalleryTimeline.sort(
                com.awd.teledrive.gallery.GalleryTimeline.dedupe(single, info), zone, info
            ).map { row ->
                DriveItem.File(
                    id = row.messageId,
                    parentChatId = row.chatId,
                    name = row.displayName,
                    size = row.byteLength,
                    mimeType = row.mimeType,
                    telegramFileId = row.telegramFileId,
                    thumbnailPath = row.thumbnailPath,
                    localPath = row.localPath?.takeIf { File(it).exists() },
                    remoteUniqueId = row.remoteUniqueId ?: "",
                    createdAt = row.uploadedAt
                )
            }
        }.flowOn(Dispatchers.Default)
    } else {
        driveRepository.getItems(if (chatId != 0L) chatId else null, virtualParentId)
            .map { list -> list.filterIsInstance<DriveItem.File>() }
    }).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val folders: StateFlow<List<DriveItem.Folder>> = driveRepository.getItems(null)
        .map { list -> list.filterIsInstance<DriveItem.Folder>() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Tracks download progress of the files in the list (including silent in-app preview downloads)
    val transfers: StateFlow<Map<String, com.awd.teledrive.data.model.TransferInfo>> =
        kotlinx.coroutines.flow.combine(
            transferRepository.transfers,
            transferRepository.previewTransfers
        ) { activeTransfers, previewMap ->
            previewMap + activeTransfers
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _decryptedPaths = MutableStateFlow<Map<Long, String>>(emptyMap())
    val decryptedPaths = _decryptedPaths.asStateFlow()

    private val _emptyFilePaths = MutableStateFlow<Map<Long, String>>(emptyMap())
    val emptyFilePaths = _emptyFilePaths.asStateFlow()

    private val _isDecrypting = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val isDecrypting = _isDecrypting.asStateFlow()

    private val _isOpening = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val isOpening = _isOpening.asStateFlow()

    private val _previewLoading = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    val previewLoading = _previewLoading.asStateFlow()

    private val _previewErrors = MutableStateFlow<Map<Long, String>>(emptyMap())
    val previewErrors = _previewErrors.asStateFlow()

    private fun isEmptyZeroFile(file: DriveItem.File): Boolean =
        !file.isEncrypted && file.size == 0L && !file.isSplit

    private fun materializeEmptyForPreview(file: DriveItem.File) {
        val existing = _emptyFilePaths.value[file.id]?.let { File(it) }
        if (existing != null && existing.isFile && existing.length() == 0L) {
            _previewLoading.value = _previewLoading.value - file.id
            _previewErrors.value = _previewErrors.value - file.id
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val empty = driveRepository.ensureEmptyZeroPreviewFile(file)
                _emptyFilePaths.value = _emptyFilePaths.value + (file.id to empty.absolutePath)
                _previewLoading.value = _previewLoading.value - file.id
                _previewErrors.value = _previewErrors.value - file.id
            } catch (e: Exception) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.gallery_viewer_failed)
                _previewLoading.value = _previewLoading.value - file.id
                _previewErrors.value = _previewErrors.value + (file.id to msg)
            }
        }
    }

    init {
        if (secureSessionManager.decryptedPassword.value == null) {
            secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
        }
        // Observe items and secure session state so completed downloads immediately clear loading
        // and trigger decryption for encrypted photos, videos, and files without manual taps.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(items, secureSessionManager.decryptedPassword) { itemList, password ->
                itemList to password
            }.collect { (itemList, password) ->
                itemList.forEach { file ->
                    if (isEmptyZeroFile(file)) {
                        if (_previewLoading.value[file.id] == true) {
                            _previewLoading.value = _previewLoading.value - file.id
                        }
                        if (_emptyFilePaths.value[file.id]?.let { File(it).isFile && File(it).length() == 0L } != true) {
                            materializeEmptyForPreview(file)
                        }
                        return@forEach
                    }
                    val hasLocalFile = file.localPath?.let { File(it).isFile && File(it).length() > 0L } == true
                    if (hasLocalFile && _previewLoading.value[file.id] == true) {
                        _previewLoading.value = _previewLoading.value - file.id
                    }
                    val hasDecrypted = _decryptedPaths.value[file.id]?.let { File(it).isFile } == true
                    if (file.isEncrypted && hasLocalFile && password != null && !hasDecrypted && !_previewErrors.value.containsKey(file.id)) {
                        decryptForPreview(file)
                    }
                }
            }
        }
    }

    fun getInitialIndex(): Int {
        val index = items.value.indexOfFirst { it.id == initialFileId }
        return if (index >= 0) index else 0
    }

    /** Explicit retry or reload for a preview item (handles both missing downloads and failed decryptions). */
    fun downloadForPreview(file: DriveItem.File) {
        // A big file in parts is opened by joining it (joinForOpen), never by fetching its first part.
        if (file.isSplit && file.totalParts > 1) return
        ensureLoadedForPreview(file, forceRetry = true)
    }

    private fun startDownload(file: DriveItem.File) {
        _previewLoading.value = _previewLoading.value + (file.id to true)
        driveRepository.downloadForPreview(file.id, file.parentChatId, file.name) { errorMessage ->
            _previewLoading.value = _previewLoading.value - file.id
            _previewErrors.value = _previewErrors.value + (file.id to errorMessage)
        }
    }

    fun saveToDevice(file: DriveItem.File) {
        driveRepository.saveToPublicStorage(file)
    }

    fun toggleStarred(item: DriveItem) {
        if (isGalleryMode) return
        viewModelScope.launch {
            driveRepository.toggleStarred(item)
        }
    }

    fun autoDownloadForPreview(file: DriveItem.File) {
        if (file.isSplit && file.totalParts > 1) return
        if (_previewErrors.value.containsKey(file.id)) return
        ensureLoadedForPreview(file, forceRetry = false)
    }

    private fun ensureLoadedForPreview(file: DriveItem.File, forceRetry: Boolean) {
        if (forceRetry) {
            _previewErrors.value = _previewErrors.value - file.id
        }
        if (isEmptyZeroFile(file)) {
            materializeEmptyForPreview(file)
            return
        }
        val localFile = file.localPath?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
        if (localFile == null) {
            if (!forceRetry && _previewLoading.value[file.id] == true) return
            startDownload(file)
        } else if (file.isEncrypted) {
            val hasDecrypted = _decryptedPaths.value[file.id]?.let { File(it).isFile } == true
            if (!hasDecrypted) {
                decryptForPreview(file)
            }
        }
    }

    private fun decryptForPreview(file: DriveItem.File) {
        if (secureSessionManager.decryptedPassword.value == null) {
            secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
        }
        val localPath = file.localPath?.takeIf { File(it).isFile } ?: run {
            startDownload(file)
            return
        }
        if (_isDecrypting.value[file.id] == true) return

        viewModelScope.launch {
            _previewErrors.value = _previewErrors.value - file.id
            _isDecrypting.value = _isDecrypting.value + (file.id to true)
            _isOpening.value = _isOpening.value + (file.id to true)
            withContext(Dispatchers.IO) {
                try {
                    val encryptedFile = File(localPath)
                    val decryptedFile = File(context.cacheDir, "prev_dec_${file.id}_${com.awd.teledrive.core.utils.SafeFileName.of(file.name)}")
                    // Ensure decryption is tracked in the Transfer menu
                    transferRepository.addTransfer(
                        fileId = file.telegramFileId,
                        remoteUniqueId = file.remoteUniqueId,
                        fileName = file.name,
                        isDownload = true,
                        totalSize = file.size,
                        status = context.getString(R.string.decrypting)
                    )

                    // Account key (3.12.0+) or the old password, whichever made the file.
                    driveKeyRing.decryptFile(encryptedFile, decryptedFile) { progress ->
                        transferRepository.updateTransferManual(
                            file.remoteUniqueId,
                            progress,
                            context.getString(R.string.decrypting_perc, (progress * 100).toInt()),
                            throttled = true
                        )
                    }

                    // Mark as Completed when done
                    transferRepository.updateTransferManual(
                        file.remoteUniqueId,
                        1.0f,
                        TransferRepository.Status.COMPLETED
                    )

                    _decryptedPaths.value = _decryptedPaths.value + (file.id to decryptedFile.absolutePath)
                    _previewErrors.value = _previewErrors.value - file.id
                    _previewLoading.value = _previewLoading.value - file.id
                } catch (e: Exception) {
                    e.printStackTrace()
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.gallery_viewer_failed)
                    _previewErrors.value = _previewErrors.value + (file.id to msg)
                    _previewLoading.value = _previewLoading.value - file.id
                    transferRepository.updateTransferManual(
                        file.remoteUniqueId,
                        0f,
                        TransferRepository.Status.FAILED + ": " + msg
                    )
                } finally {
                    _isDecrypting.value = _isDecrypting.value - file.id
                    _isOpening.value = _isOpening.value - file.id
                }
            }
        }
    }

    /** Joining a big file stored in parts so it can be opened (progress 0..1, the joined file, or an error). */
    data class JoinState(val progress: Float = 0f, val path: String? = null, val error: String? = null)

    private val _joins = MutableStateFlow<Map<Long, JoinState>>(emptyMap())
    val joins = _joins.asStateFlow()
    private val joinJobs = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

    fun joinForOpen(file: DriveItem.File) {
        if (joinJobs[file.id]?.isActive == true) return
        if (_joins.value[file.id]?.path?.let { File(it).isFile } == true) return
        _joins.value = _joins.value + (file.id to JoinState())
        joinJobs[file.id] = viewModelScope.launch(Dispatchers.IO) {
            var lastShown = -1
            try {
                val joined = driveRepository.joinSplitToCache(file) { p ->
                    val pct = (p * 100).toInt()
                    if (pct != lastShown) {
                        lastShown = pct
                        _joins.value = _joins.value + (file.id to JoinState(progress = p.coerceIn(0f, 1f)))
                    }
                }
                _joins.value = _joins.value + (file.id to JoinState(progress = 1f, path = joined.absolutePath))
            } catch (e: kotlinx.coroutines.CancellationException) {
                _joins.value = _joins.value - file.id
                throw e
            } catch (e: Exception) {
                _joins.value = _joins.value + (file.id to JoinState(error = e.message ?: context.getString(R.string.save_file_error)))
            }
        }
    }

    fun cancelJoin(file: DriveItem.File) {
        joinJobs.remove(file.id)?.cancel()
        _joins.value = _joins.value - file.id
    }

    private val splitStreams = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** An address the built-in player can read for a big video stored in parts; null if it cannot be opened. */
    suspend fun openSplitStream(file: DriveItem.File): String? {
        splitStreams[file.id]?.let { return it }
        val uri = driveRepository.openSplitStream(file) ?: return null
        splitStreams[file.id] = uri
        return uri
    }

    override fun onCleared() {
        super.onCleared()
        joinJobs.values.forEach { it.cancel() }
        splitStreams.values.forEach { runCatching { driveRepository.closeSplitStream(it) } }
        splitStreams.clear()
        // Cleanup decrypted and materialized empty preview files
        _decryptedPaths.value.values.forEach { path ->
            try { File(path).delete() } catch (e: Exception) {}
        }
        _emptyFilePaths.value.values.forEach { path ->
            try { File(path).delete() } catch (e: Exception) {}
        }
    }

    fun deleteItem(file: DriveItem.File) {
        if (isGalleryMode) return // Gallery backups are never deleted from the viewer.
        viewModelScope.launch {
            driveRepository.moveToTrash(listOf(file))
        }
    }

    fun moveItem(file: DriveItem.File, targetChatId: Long) {
        if (isGalleryMode) return
        viewModelScope.launch {
            val destination = if (targetChatId == 0L) driveRepository.getSavedMessagesChatId() else targetChatId
            driveRepository.moveItems(file.parentChatId, destination, listOf(file.id))
        }
    }
}
