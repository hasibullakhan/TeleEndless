package com.awd.teledrive.ui.screens.home

import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.catch
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.core.ConnectivityObserver
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.data.repository.AuthRepository
import com.awd.teledrive.data.repository.BatchItemState
import com.awd.teledrive.data.repository.BatchTrackableItem
import com.awd.teledrive.data.repository.DriveRepository
import com.awd.teledrive.data.repository.HomeIncomingPhase
import com.awd.teledrive.data.repository.HomeIncomingUpload
import com.awd.teledrive.data.repository.IncomingUploadMatcher
import com.awd.teledrive.data.repository.OfflineHierarchyHelper
import com.awd.teledrive.data.repository.PendingUploadSource
import com.awd.teledrive.data.repository.ShareRepository
import com.awd.teledrive.data.repository.TelegramUserProfile
import com.awd.teledrive.data.repository.TransferBatchSessionTracker
import com.awd.teledrive.data.repository.TransferBatchSummary
import com.awd.teledrive.data.repository.TransferRepository
import com.awd.teledrive.data.repository.paceBatchSummary
import com.awd.teledrive.data.secure.MasterPasswordService
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.MoveCopyDestination
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import javax.inject.Inject

enum class SortOrder {
    NAME, DATE, SIZE
}

enum class FilterType {
    ALL, PHOTOS, VIDEOS, AUDIO, DOCUMENTS, APKS
}

enum class HomeSection {
    HOME, RECENT, OFFLINE, TRASH
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val driveRepository: DriveRepository,
    private val shareRepository: ShareRepository,
    private val transferRepository: TransferRepository,
    private val connectivityObserver: ConnectivityObserver,
    private val masterPasswordService: MasterPasswordService,
    private val secureSessionManager: SecureSessionManager,
    private val cloudUsageRepository: com.awd.teledrive.data.repository.CloudUsageRepository,
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) : ViewModel() {
    companion object {
        /** Queues uploads independently of the screen (shared by every HomeViewModel instance). */
        private val submissionScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        private val submissionMutex = Mutex()
    }


    val userProfile: StateFlow<TelegramUserProfile?> = authRepository.userProfile

    val connectivityStatus = connectivityObserver.status
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectivityObserver.Status.Available)

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _sortOrder = MutableStateFlow(SortOrder.DATE)
    val sortOrder = _sortOrder.asStateFlow()

    private val _sortAscending = MutableStateFlow(false)
    val sortAscending = _sortAscending.asStateFlow()

    private val _filterType = MutableStateFlow(FilterType.ALL)
    val filterType = _filterType.asStateFlow()

    private val _currentSection = MutableStateFlow(HomeSection.HOME)
    val currentSection = _currentSection.asStateFlow()

    private val _currentFolderId = MutableStateFlow<Long?>(null)
    val currentFolderId = _currentFolderId.asStateFlow()

    private val _currentVirtualFolderId = MutableStateFlow("0")
    val currentVirtualFolderId = _currentVirtualFolderId.asStateFlow()

    private val _currentFolderName = MutableStateFlow<String?>(null)
    val currentFolderName = _currentFolderName.asStateFlow()

    private val _isGridView = MutableStateFlow(value = false)
    val isGridView = _isGridView.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing = _isRefreshing.asStateFlow()

    private val _isInitialLoading = MutableStateFlow(true)
    val isInitialLoading = _isInitialLoading.asStateFlow()

    private val _isSyncingMetadata = MutableStateFlow(false)
    val isSyncingMetadata = _isSyncingMetadata.asStateFlow()

    private val _listReloadTrigger = MutableStateFlow(0)
    private val _listLoadError = MutableStateFlow<String?>(null)
    val listLoadError: StateFlow<String?> = _listLoadError.asStateFlow()
    fun retryListLoad() {
        _listLoadError.value = null
        _listReloadTrigger.value = _listReloadTrigger.value + 1
    }

    val pausedMoves = driveRepository.pausedMoves
    val splitNotices = driveRepository.splitNotices
    val channelDeleteOffer = driveRepository.channelDeleteOffer
    val backgroundOpCompletedEvents = transferRepository.backgroundOpCompletedEvents
    fun clearSplitNotices() = driveRepository.clearSplitNotices()
    fun decidePausedJob(id: String, resume: Boolean) = driveRepository.decidePausedJob(id, resume)
    fun dismissPausedJobNotice(id: String) = driveRepository.dismissPausedJobNotice(id)
    fun clearChannelDeleteOffer() = driveRepository.clearChannelDeleteOffer()
    fun confirmDeleteMovedSourceChannel(channelChatId: Long) = driveRepository.confirmDeleteMovedSourceChannel(channelChatId)

    /** The whole account's cloud usage: Drive + Gallery + Vault. */
    val totalStorageUsed: StateFlow<Long> = cloudUsageRepository.usage.map { it.totalBytes }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val allFolders: StateFlow<List<DriveItem.Folder>> = driveRepository.getAllAvailableFolders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeTransfers: StateFlow<List<TransferInfo>> = transferRepository.transfers
        .map { map ->
            map.values.mapNotNull { info ->
                if (info.status == TransferRepository.Status.DOWNLOADING ||
                    info.status == TransferRepository.Status.UPLOADING ||
                    info.status == TransferRepository.Status.QUEUED
                ) {
                    // Quantize progress to 1% steps so HomeScreen doesn't recompose 60 times/sec on sub-percent float updates
                    val quantizedProgress = ((info.progress * 100f).toInt().coerceIn(0, 100)) / 100f
                    info.copy(progress = quantizedProgress, downloadedSize = 0L)
                } else {
                    null
                }
            }
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val uploadBatchTracker = TransferBatchSessionTracker(isDownload = false)
    private val downloadBatchTracker = TransferBatchSessionTracker(isDownload = true)

    val uploadBatchSummary: StateFlow<TransferBatchSummary?> = combine(
        transferRepository.transfers,
        driveRepository.homeIncomingUploads,
        authRepository.activeSlotId
    ) { transfersMap, incomingList, rawSlot ->
        val activeSlot = rawSlot.ifBlank { "default" }
        val aliases = LinkedHashMap<String, String>(transferRepository.migrationAliasesSnapshot())
        val slotIncoming = incomingList.filter { IncomingUploadMatcher.normalizeSlot(it.slot) == activeSlot }
        for (inc in slotIncoming) {
            val tk = inc.transferKey
            if (!tk.isNullOrBlank()) {
                aliases[inc.id] = tk
            }
        }
        fun resolveKey(k: String): String {
            var cur = k
            var hops = 0
            while (hops < 16) {
                val next = aliases[cur] ?: break
                if (next == cur) break
                cur = next
                hops++
            }
            return cur
        }

        val transferResolvedKeys = HashSet<String>(transfersMap.size)
        val items = ArrayList<BatchTrackableItem>(transfersMap.size + slotIncoming.size)
        for ((mapKey, info) in transfersMap) {
            if (info.isDownload) continue
            val rawKey = info.remoteUniqueId.ifBlank { mapKey }
            transferResolvedKeys.add(resolveKey(rawKey))
            val state = when (info.status) {
                TransferRepository.Status.UPLOADING -> BatchItemState.ACTIVE_RUNNING
                TransferRepository.Status.QUEUED -> BatchItemState.ACTIVE_WAITING
                TransferRepository.Status.COMPLETED -> BatchItemState.COMPLETED
                else -> BatchItemState.TERMINAL_OTHER
            }
            items.add(
                BatchTrackableItem(
                    key = rawKey,
                    fileName = info.fileName,
                    totalBytes = info.totalSize.coerceAtLeast(0L),
                    doneBytes = info.downloadedSize.coerceAtLeast(0L),
                    progress = info.progress.coerceIn(0f, 1f),
                    state = state
                )
            )
        }
        for (inc in slotIncoming) {
            val resolvedTk = inc.transferKey?.takeIf { it.isNotBlank() }?.let { resolveKey(it) }
            if (resolvedTk != null && transferResolvedKeys.contains(resolvedTk)) continue
            val state = when (inc.phase) {
                HomeIncomingPhase.UPLOADING,
                HomeIncomingPhase.PREPARING,
                HomeIncomingPhase.LOCKING -> BatchItemState.ACTIVE_RUNNING
                HomeIncomingPhase.WAITING -> BatchItemState.ACTIVE_WAITING
                HomeIncomingPhase.COMPLETED -> BatchItemState.COMPLETED
                HomeIncomingPhase.FAILED,
                HomeIncomingPhase.CANCELLED -> BatchItemState.TERMINAL_OTHER
            }
            val totalBytes = inc.totalSize.coerceAtLeast(0L)
            val progress = inc.progress.coerceIn(0f, 1f)
            items.add(
                BatchTrackableItem(
                    key = inc.id,
                    fileName = inc.fileName,
                    totalBytes = totalBytes,
                    doneBytes = (progress * totalBytes).toLong().coerceIn(0L, totalBytes),
                    progress = progress,
                    state = state
                )
            )
        }
        uploadBatchTracker.update(items, aliases)
    }
        .distinctUntilChanged()
        .paceBatchSummary(250L)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val downloadBatchSummary: StateFlow<TransferBatchSummary?> = transferRepository.transfers
        .map { transfersMap ->
            val aliases = transferRepository.migrationAliasesSnapshot()
            val items = ArrayList<BatchTrackableItem>()
            for ((mapKey, info) in transfersMap) {
                if (!info.isDownload) continue
                val rawKey = info.remoteUniqueId.ifBlank { mapKey }
                val state = when (info.status) {
                    TransferRepository.Status.DOWNLOADING -> BatchItemState.ACTIVE_RUNNING
                    TransferRepository.Status.QUEUED -> BatchItemState.ACTIVE_WAITING
                    TransferRepository.Status.COMPLETED -> BatchItemState.COMPLETED
                    else -> BatchItemState.TERMINAL_OTHER
                }
                items.add(
                    BatchTrackableItem(
                        key = rawKey,
                        fileName = info.fileName,
                        totalBytes = info.totalSize.coerceAtLeast(0L),
                        doneBytes = info.downloadedSize.coerceAtLeast(0L),
                        progress = info.progress.coerceIn(0f, 1f),
                        state = state
                    )
                )
            }
            downloadBatchTracker.update(items, aliases)
        }
        .distinctUntilChanged()
        .paceBatchSummary(250L)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Lightweight active transfer count for the drawer badge — never triggers Home recomposition on byte ticks. */
    val activeTransferCount: StateFlow<Int> = combine(
        uploadBatchSummary,
        downloadBatchSummary
    ) { up, down ->
        (up?.activeCount ?: 0) + (down?.activeCount ?: 0)
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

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
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val suggestedFiles: StateFlow<List<DriveItem.File>> = driveRepository.getRecentFilesFlow()
        .map { files ->
            files.sortedWith(
                compareByDescending<DriveItem.File> { it.isStarred }
                    .thenByDescending { it.createdAt }
            ).take(8)
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Scroll positions per folder; kept here so they survive opening a file and coming back. */
    val scrollMemory = HomeScrollMemory()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val folderContent: StateFlow<FolderContent?> = combine<Any?, kotlinx.coroutines.flow.Flow<FolderContent>>(
        listOf<kotlinx.coroutines.flow.Flow<Any?>>(
            _currentSection,
            _currentFolderId,
            _currentVirtualFolderId,
            _searchQuery,
            _sortOrder,
            _sortAscending,
            _filterType,
            driveRepository.getSavedMessagesChatIdFlow(),
            _listReloadTrigger
        )
    ) { arr ->
        val section = arr[0] as HomeSection
        val folderId = arr[1] as? Long
        val virtualId = arr[2] as String
        val query = arr[3] as String
        val order = arr[4] as SortOrder
        val ascending = arr[5] as Boolean
        val filter = arr[6] as FilterType

        val activeSlot = authRepository.activeSlotId.value.ifBlank { "default" }
        val savedChatId = arr[7] as Long

        val baseFlow = when (section) {
            HomeSection.HOME -> combine(
                driveRepository.getItems(folderId, virtualId, query),
                driveRepository.optimisticFolders,
                authRepository.activeSlotId
            ) { realItems, optimistic, slot ->
                val resolvedSlot = slot.ifBlank { activeSlot }
                val realFolders = realItems.filterIsInstance<DriveItem.Folder>()
                if (realFolders.isNotEmpty() && optimistic.isNotEmpty()) {
                    driveRepository.onRealFoldersObserved(resolvedSlot, realFolders)
                }
                com.awd.teledrive.data.repository.OptimisticHomeFolderMerger.merge(
                    realItems = realItems,
                    optimistic = optimistic,
                    activeSlot = resolvedSlot,
                    currentFolderId = folderId,
                    currentVirtualFolderId = virtualId,
                    savedMessagesChatId = savedChatId,
                    searchQuery = query
                )
            }
            HomeSection.RECENT -> driveRepository.getRecentFilesFlow().map { list ->
                if (query.isBlank()) list else list.filter { it.name.contains(query, ignoreCase = true) }
            }
            HomeSection.OFFLINE -> driveRepository.getOfflineItemsFlow(
                folderId = folderId,
                virtualParentId = virtualId,
                searchQuery = query
            )
            HomeSection.TRASH -> driveRepository.getTrashedItemsFlow().map { list ->
                if (query.isBlank()) list else list.filter { it.name.contains(query, ignoreCase = true) }
            }
        }

        baseFlow.map { allItems ->
            val items = allItems.filter { item ->
                !(item is DriveItem.Folder && item.isSecure)
            }

            val filteredByType = when (filter) {
                FilterType.ALL -> items
                FilterType.PHOTOS -> items.filter { it is DriveItem.File && it.mimeType.startsWith("image/") }
                FilterType.VIDEOS -> items.filter { it is DriveItem.File && it.mimeType.startsWith("video/") }
                FilterType.AUDIO -> items.filter { it is DriveItem.File && it.mimeType.startsWith("audio/") }
                FilterType.DOCUMENTS -> items.filter {
                    it is DriveItem.File &&
                        !it.mimeType.startsWith("image/") &&
                        !it.mimeType.startsWith("video/") &&
                        !it.mimeType.startsWith("audio/") &&
                        !it.isApkFile()
                }
                FilterType.APKS -> items.filter { it is DriveItem.File && it.isApkFile() }
            }

            val (folders, files) = filteredByType.partition { it is DriveItem.Folder }

            val sortedFolders = when (order) {
                SortOrder.NAME -> if (ascending) folders.sortedBy { it.name.lowercase() } else folders.sortedByDescending { it.name.lowercase() }
                SortOrder.SIZE -> if (ascending) {
                    folders.sortedBy { (it as? DriveItem.Folder)?.totalSize ?: 0L }
                } else {
                    folders.sortedByDescending { (it as? DriveItem.Folder)?.totalSize ?: 0L }
                }
                SortOrder.DATE -> {
                    if (section == HomeSection.TRASH) {
                        if (ascending) folders.sortedBy { it.trashedAt ?: it.createdAt }
                        else folders.sortedByDescending { it.trashedAt ?: it.createdAt }
                    } else {
                        if (ascending) folders.sortedBy { it.createdAt.takeIf { ts -> ts > 0L } ?: it.id }
                        else folders.sortedByDescending { it.createdAt.takeIf { ts -> ts > 0L } ?: it.id }
                    }
                }
            }

            val sortedFiles = when (order) {
                SortOrder.NAME -> if (ascending) files.sortedBy { it.name.lowercase() } else files.sortedByDescending { it.name.lowercase() }
                SortOrder.DATE -> if (section == HomeSection.TRASH) {
                    if (ascending) files.sortedWith(compareBy<DriveItem> { it.trashedAt ?: it.createdAt }.thenBy { it.name.lowercase() }.thenBy { it.id })
                    else files.sortedWith(compareByDescending<DriveItem> { it.trashedAt ?: it.createdAt }.thenBy { it.name.lowercase() }.thenByDescending { it.id })
                } else {
                    if (ascending) files.sortedWith(compareBy<DriveItem> { it.createdAt }.thenBy { it.name.lowercase() }.thenBy { it.id })
                    else files.sortedWith(compareByDescending<DriveItem> { it.createdAt }.thenBy { it.name.lowercase() }.thenByDescending { it.id })
                }
                SortOrder.SIZE -> if (ascending) {
                    files.sortedBy { (it as? DriveItem.File)?.size ?: 0L }
                } else {
                    files.sortedByDescending { (it as? DriveItem.File)?.size ?: 0L }
                }
            }

            val sorted = sortedFolders + sortedFiles
            val unique = sorted.distinctBy { it.uniqueKey }
            if (_listLoadError.value != null) _listLoadError.value = null
            FolderContent(folderContentKey(section, folderId, virtualId), unique)
        }
    }.flatMapLatest { it }
        .retryWhen { error, attempt ->
            if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
            if (attempt >= com.awd.teledrive.data.repository.VerificationPolicy.FLOW_MAX_RETRIES.toLong()) {
                android.util.Log.e("Home", "Drive list retries exhausted ($attempt)", error)
                com.awd.teledrive.core.CrashLog.record("items failed exhausted ${error.javaClass.simpleName}")
                return@retryWhen false
            }
            android.util.Log.e("Home", "Drive list failed (attempt ${attempt + 1}), resubscribing", error)
            com.awd.teledrive.core.CrashLog.record("items failed ${error.javaClass.simpleName}")
            kotlinx.coroutines.delay(com.awd.teledrive.data.repository.VerificationPolicy.flowRetryBackoffMs(attempt))
            true
        }
        .catch { error ->
            if (error !is Exception || error is kotlinx.coroutines.CancellationException) throw error
            android.util.Log.e("Home", "List mapping failed", error)
            _listLoadError.value = "Could not load items (${error.javaClass.simpleName}). Tap Retry to reload."
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val items: StateFlow<List<DriveItem>> = folderContent
        .map { it?.items ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * In-folder upload placeholders visible in the currently open Home folder.
     * Deduplicated against real confirmed files on the exact same emission for zero-flicker hand-over.
     */
    val folderIncomingUploads: StateFlow<List<HomeIncomingUpload>> = combine<Any?, List<HomeIncomingUpload>>(
        listOf<kotlinx.coroutines.flow.Flow<Any?>>(
            driveRepository.homeIncomingUploads,
            authRepository.activeSlotId,
            _currentSection,
            _currentFolderId,
            _currentVirtualFolderId,
            _searchQuery,
            _filterType,
            driveRepository.getSavedMessagesChatIdFlow(),
            folderContent
        )
    ) { arr ->
        @Suppress("UNCHECKED_CAST")
        val uploads = arr[0] as List<HomeIncomingUpload>
        val slot = arr[1] as String
        val section = arr[2] as HomeSection
        val folderId = arr[3] as? Long
        val virtualId = arr[4] as String
        val query = arr[5] as String
        val filter = arr[6] as FilterType
        val savedChatId = arr[7] as Long
        val content = arr[8] as? FolderContent

        if (section != HomeSection.HOME || uploads.isEmpty()) return@combine emptyList()

        val realFiles = content?.items?.filterIsInstance<DriveItem.File>().orEmpty()
        if (realFiles.isNotEmpty()) {
            driveRepository.onRealFolderFilesObserved(slot, realFiles)
        }
        val realFileIds = realFiles.mapTo(HashSet(realFiles.size)) { it.id }
        val completedSplitGroups = realFiles.mapNotNullTo(HashSet()) { f ->
            f.splitGroupId?.takeIf { !f.isSplitUploadPending && !f.splitIncomplete }
        }

        IncomingUploadMatcher.visibleForFolder(
            uploads = uploads,
            activeSlot = slot,
            currentFolderId = folderId,
            currentVirtualFolderId = virtualId,
            savedMessagesChatId = savedChatId,
            searchQuery = query,
            filterType = filter,
            realFileIds = realFileIds,
            completedSplitGroups = completedSplitGroups
        )
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // Make sure the hidden encryption key exists before the first encrypted upload.
        viewModelScope.launch(Dispatchers.IO) {
            try {
                masterPasswordService.getOrCreateDefaultPassword()
            } catch (_: Exception) {
            }
        }
        authRepository.fetchUserProfile()
        fetchItems()
        var lastObservedSlot = authRepository.activeSlotId.value
        viewModelScope.launch {
            authRepository.activeSlotId.collect { slot ->
                if (slot != lastObservedSlot) {
                    lastObservedSlot = slot
                    _currentSection.value = HomeSection.HOME
                    _currentFolderId.value = null
                    _currentVirtualFolderId.value = "0"
                    _currentFolderName.value = null
                    _searchQuery.value = ""
                    _filterType.value = FilterType.ALL
                    uploadBatchTracker.reset()
                    downloadBatchTracker.reset()
                    secureSessionManager.clearSession()
                    fetchItems()
                }
            }
        }
    }

    val savedAccounts: StateFlow<List<TelegramUserProfile>> = authRepository.savedAccounts
    val activeSlotId: StateFlow<String> = authRepository.activeSlotId

    fun switchAccount(slotId: String) {
        authRepository.switchToAccount(slotId)
    }

    fun startAddNewAccount() {
        authRepository.startAddNewAccount()
    }

    fun setSection(section: HomeSection) {
        val previousSection = _currentSection.value
        _currentSection.value = section
        if (section != HomeSection.HOME || previousSection == HomeSection.OFFLINE) {
            _currentFolderId.value = null
            _currentVirtualFolderId.value = "0"
            _currentFolderName.value = null
        }
    }

    fun setSortOrder(order: SortOrder) {
        if (_sortOrder.value == order) {
            _sortAscending.value = !_sortAscending.value
        } else {
            _sortOrder.value = order
            _sortAscending.value = (order == SortOrder.NAME)
        }
    }

    fun toggleSortDirection() {
        _sortAscending.value = !_sortAscending.value
    }

    fun setFilterType(type: FilterType) {
        _filterType.value = type
    }

    fun onSearchQueryChange(query: String) {
        _searchQuery.value = query
    }

    fun toggleViewMode() {
        _isGridView.value = !_isGridView.value
    }

    fun cancelTransfer(remoteUniqueId: String) {
        transferRepository.cancelTransfer(remoteUniqueId)
    }

    fun cancelAllUploads() {
        transferRepository.cancelAllUploads()
    }

    fun cancelAllDownloads() {
        transferRepository.cancelAllDownloads()
    }

    fun createManualCloudBackup() {
        driveRepository.createManualCloudBackup()
    }

    fun navigateToFolder(folderId: Long?, virtualId: String?, folderName: String?) {
        val stayingInOffline = _currentSection.value == HomeSection.OFFLINE
        if (!stayingInOffline) {
            _currentSection.value = HomeSection.HOME
        }
        val previousFolderId = _currentFolderId.value
        _currentFolderId.value = folderId
        _currentVirtualFolderId.value = virtualId ?: "0"
        _currentFolderName.value = folderName
        if (!stayingInOffline && folderId != previousFolderId) {
            fetchItems()
        }
    }

    fun navigateBack() {
        if (_currentSection.value == HomeSection.OFFLINE) {
            val target = OfflineHierarchyHelper.resolveOfflineBackTarget(
                currentFolderId = _currentFolderId.value,
                currentVirtualFolderId = _currentVirtualFolderId.value,
                allFolders = allFolders.value
            )
            if (target != null) {
                _currentFolderId.value = target.folderId
                _currentVirtualFolderId.value = target.virtualFolderId
                _currentFolderName.value = target.folderName
            } else {
                _currentSection.value = HomeSection.HOME
                _currentFolderId.value = null
                _currentVirtualFolderId.value = "0"
                _currentFolderName.value = null
            }
            return
        }
        if (_currentSection.value != HomeSection.HOME) {
            _currentSection.value = HomeSection.HOME
            return
        }
        if (_currentVirtualFolderId.value != "0") {
            val parentId = driveRepository.getParentVirtualId(_currentVirtualFolderId.value)
            val parentName = if (parentId != "0") {
                driveRepository.getVirtualFolderName(parentId)
            } else if (_currentFolderId.value != null) {
                allFolders.value.find { !it.isVirtual && it.telegramChatId == _currentFolderId.value }?.name
            } else {
                null
            }
            navigateToFolder(_currentFolderId.value, parentId, parentName)
        } else if (_currentFolderId.value != null) {
            navigateToFolder(null, "0", null)
        }
    }

    fun createFolder(name: String, isVirtual: Boolean = true, isSecure: Boolean = false) {
        viewModelScope.launch {
            if (isSecure) {
                driveRepository.createSecureFolder(name)
            } else if (isVirtual) {
                val parentId = if (_currentVirtualFolderId.value != "0") {
                    _currentVirtualFolderId.value
                } else if (_currentFolderId.value != null) {
                    _currentFolderId.value.toString()
                } else {
                    "0"
                }

                val isParentSecure = if (parentId.startsWith("vf_")) {
                    driveRepository.isVirtualFolderSecure(parentId)
                } else {
                    driveRepository.isChatSecure(parentId.toLongOrNull() ?: 0L)
                }

                driveRepository.createVirtualFolder(name, parentId, isSecure = isParentSecure)
            } else {
                if (_currentFolderId.value == null && _currentVirtualFolderId.value == "0") {
                    driveRepository.createFolder(name)
                } else {
                    val parentId = if (_currentVirtualFolderId.value != "0") {
                        _currentVirtualFolderId.value
                    } else {
                        _currentFolderId.value?.toString() ?: "0"
                    }
                    driveRepository.createVirtualFolder(name, parentId, isSecure = false)
                }
            }
        }
    }

    /**
     * Encryption no longer asks the user for a password: TeleNest keeps its own key on the device
     * (an existing master password stays the key, so older encrypted files still open).
     */
    fun isPasswordSet() = true

    fun fetchItems(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            val hasLocalItems = !folderContent.value?.items.isNullOrEmpty()
            if (!hasLocalItems) {
                _isInitialLoading.value = true
            } else if (forceRefresh) {
                _isRefreshing.value = true
            }
            _isSyncingMetadata.value = true

            driveRepository.fetchFiles(_currentFolderId.value, forceRefresh = forceRefresh)

            if (_currentFolderId.value == null && !hasLocalItems) {
                kotlinx.coroutines.withTimeoutOrNull(15000) {
                    driveRepository.getSavedMessagesChatIdFlow().collect { id ->
                        if (id != 0L) {
                            kotlinx.coroutines.delay(600)
                            _isSyncingMetadata.value = false
                            _isInitialLoading.value = false
                            _isRefreshing.value = false
                            throw kotlinx.coroutines.CancellationException()
                        }
                    }
                }
            } else if (forceRefresh) {
                kotlinx.coroutines.delay(450)
            }
            _isSyncingMetadata.value = false
            _isInitialLoading.value = false
            _isRefreshing.value = false
        }
    }

    fun refreshItems() {
        fetchItems(forceRefresh = true)
    }

    private val uploadSubmissionMutex get() = submissionMutex

    fun uploadFile(
        filePath: String,
        fileName: String,
        encryptFile: Boolean = false,
        sendAsDirectMedia: Boolean = false
    ) {
        uploadSources(listOf(PendingUploadSource.FromFile(File(filePath), fileName)), null, encryptFile, sendAsDirectMedia, null)
    }

    fun uploadBatch(
        files: List<Pair<File, String>>,
        destination: MoveCopyDestination?,
        encryptFile: Boolean,
        sendAsDirectMedia: Boolean,
        newPassword: String?
    ) {
        uploadSources(
            sources = files.map { (file, name) -> PendingUploadSource.FromFile(file, name) },
            destination = destination,
            encryptFile = encryptFile,
            sendAsDirectMedia = sendAsDirectMedia,
            newPassword = newPassword
        )
    }

    /**
     * Registers in-folder placeholders immediately and starts background staging + 3-lane parallel
     * upload without blocking the user in a preparing dialog.
     */
    fun uploadSources(
        sources: List<PendingUploadSource>,
        destination: MoveCopyDestination?,
        encryptFile: Boolean,
        sendAsDirectMedia: Boolean,
        newPassword: String?
    ) {
        if (sources.isEmpty()) return
        val chatId = if (destination == null) _currentFolderId.value
            else destination.targetChatId.takeUnless { destination.isRoot || it == 0L }
        val virtualId = when {
            destination == null -> _currentVirtualFolderId.value
            destination.isVirtual && !destination.isRoot -> destination.targetVirtualId.ifBlank { "0" }
            else -> "0"
        }
        val slot = activeSlotId.value
        if (!newPassword.isNullOrBlank() && !masterPasswordService.isPasswordSet()) {
            submissionScope.launch {
                uploadSubmissionMutex.withLock {
                    if (activeSlotId.value != slot) return@withLock
                    if (!masterPasswordService.isPasswordSet()) {
                        masterPasswordService.setPassword(newPassword)
                        secureSessionManager.setSessionPassword(newPassword)
                    }
                    driveRepository.submitHomeUploadBatch(
                        sources = sources,
                        chatId = chatId,
                        virtualFolderId = virtualId,
                        encryptFile = encryptFile,
                        sendAsDirectMedia = sendAsDirectMedia
                    )
                }
            }
        } else {
            driveRepository.submitHomeUploadBatch(
                sources = sources,
                chatId = chatId,
                virtualFolderId = virtualId,
                encryptFile = encryptFile,
                sendAsDirectMedia = sendAsDirectMedia
            )
        }
    }

    fun cancelIncomingUpload(incomingId: String) {
        driveRepository.cancelHomeIncomingUpload(incomingId)
    }

    fun retryIncomingUpload(incomingId: String) {
        driveRepository.retryHomeIncomingUpload(incomingId)
    }

    fun removeIncomingUpload(incomingId: String) {
        driveRepository.removeHomeIncomingUpload(incomingId)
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

    fun deleteItems(itemsToDelete: List<DriveItem>) {
        viewModelScope.launch {
            driveRepository.moveToTrash(itemsToDelete)
        }
    }

    fun permanentlyDeleteItems(itemsToDelete: List<DriveItem>) {
        viewModelScope.launch {
            driveRepository.permanentlyDeleteItems(itemsToDelete)
        }
    }

    fun restoreItemsFromTrash(itemsToRestore: List<DriveItem>) {
        viewModelScope.launch {
            driveRepository.restoreFromTrash(itemsToRestore)
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            driveRepository.emptyTrash()
        }
    }

    fun setItemsOfflineAvailable(items: List<DriveItem>, makeOffline: Boolean) {
        viewModelScope.launch {
            driveRepository.setItemsOfflineAvailable(items, makeOffline)
        }
    }

    suspend fun estimateOfflineDownloadBytes(items: List<DriveItem>): Pair<Int, Long> =
        driveRepository.estimateOfflineDownloadBytes(items)

    fun moveItems(ids: Set<Long>, targetChatId: Long) {
        val fromChatId = _currentFolderId.value ?: driveRepository.getSavedMessagesChatId()
        val destination = if (targetChatId == 0L) driveRepository.getSavedMessagesChatId() else targetChatId

        if (fromChatId != 0L && fromChatId != destination) {
            viewModelScope.launch {
                driveRepository.moveItems(fromChatId, destination, ids.toList())
            }
        }
    }

    fun moveOrCopyItems(
        itemsToProcess: List<DriveItem>,
        destination: MoveCopyDestination,
        isCopy: Boolean,
        onComplete: (Int) -> Unit = {}
    ) {
        driveRepository.moveOrCopyItems(itemsToProcess, destination, isCopy, onComplete)
    }

    fun cancelBackgroundOp(opId: String) {
        transferRepository.cancelBackgroundOp(opId)
    }

    fun createFolderForPicker(
        name: String,
        isVirtual: Boolean,
        parentVirtualId: String = "0",
        onCreated: (MoveCopyDestination?) -> Unit
    ) {
        driveRepository.createFolderForPicker(name, isVirtual, parentVirtualId, onCreated)
    }

    fun moveFolderContentsAndDelete(folderChatId: Long, targetChatId: Long) {
        val destination = if (targetChatId == 0L) driveRepository.getSavedMessagesChatId() else targetChatId
        viewModelScope.launch {
            driveRepository.moveFolderContentsAndDelete(folderChatId, destination)
        }
    }

    fun toggleStarred(item: DriveItem) {
        viewModelScope.launch {
            driveRepository.toggleStarred(item)
        }
    }

    fun setItemsStarred(items: List<DriveItem>, starred: Boolean) {
        driveRepository.setStarred(items, starred)
    }

    fun renameItem(item: DriveItem, newName: String) {
        viewModelScope.launch {
            driveRepository.renameItem(item, newName)
        }
    }

    fun setFolderColor(folder: DriveItem.Folder, colorHex: String?) {
        driveRepository.setFolderColor(folder, colorHex)
    }

    fun getFolderInviteLink(chatId: Long, onResult: (String?) -> Unit) {
        shareRepository.getFolderInviteLink(chatId, onResult)
    }

    fun getFolderMembers(chatId: Long, onResult: (List<TdApi.User>) -> Unit) {
        shareRepository.getChatMembers(chatId, onResult)
    }

    /** Forwards [file] from its own chat (never the open folder: Recent, Offline and search mix chats). */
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

/** The items on screen, with the place they belong to (so the screen knows they are not stale). */
data class FolderContent(val key: String, val items: List<DriveItem>)

fun folderContentKey(section: HomeSection, folderId: Long?, virtualId: String): String =
    "${section.name}_${folderId ?: "root"}_$virtualId"

/** Saved list/grid scroll positions per folder, and which folder's position is on screen now. */
class HomeScrollMemory {
    val positions = HashMap<String, Pair<Int, Int>>()
    var restoredKey: String? = null
}
