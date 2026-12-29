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

    private val _navState = MutableStateFlow(FolderNavState())
    val navState: StateFlow<FolderNavState> = _navState.asStateFlow()

    val currentSection: StateFlow<HomeSection> = _navState
        .map { it.section }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, HomeSection.HOME)

    val currentFolderId: StateFlow<Long?> = _navState
        .map { it.folderId }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val currentVirtualFolderId: StateFlow<String> = _navState
        .map { it.virtualFolderId }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "0")

    val currentFolderName: StateFlow<String?> = _navState
        .map { it.folderName }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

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

    /** Triple-capped LRU cache of recent folder listings (12 entries / 4,000 items / 4 MB) for instant Back navigation. */
    private val folderContentCache = FolderContentLruCache(
        maxEntries = 12,
        maxTotalItems = 4_000,
        maxEstimatedBytes = 4L * 1024L * 1024L
    )
    private var fetchItemsJob: kotlinx.coroutines.Job? = null

    val pausedMoves = driveRepository.pausedMoves
    val splitNotices = driveRepository.splitNotices
    val channelDeleteOffer = driveRepository.channelDeleteOffer
    val lastDeleteOutcome = driveRepository.lastDeleteOutcome
    val backgroundOpCompletedEvents = transferRepository.backgroundOpCompletedEvents
    fun clearSplitNotices() = driveRepository.clearSplitNotices()
    fun decidePausedJob(id: String, resume: Boolean) = driveRepository.decidePausedJob(id, resume)
    fun dismissPausedJobNotice(id: String) = driveRepository.dismissPausedJobNotice(id)
    fun clearChannelDeleteOffer() = driveRepository.clearChannelDeleteOffer()
    fun clearDeleteOutcome() = driveRepository.clearDeleteOutcome()
    fun retryDeleteOutcome(outcome: com.awd.teledrive.data.repository.DeleteOutcome) {
        driveRepository.clearDeleteOutcome()
        if (outcome.retryItems.isEmpty()) return
        if (outcome.isPermanent) {
            permanentlyDeleteItems(outcome.retryItems)
        } else {
            deleteItems(outcome.retryItems)
        }
    }
    fun confirmDeleteMovedSourceChannel(channelChatId: Long) = driveRepository.confirmDeleteMovedSourceChannel(channelChatId)

    /** The whole account's cloud usage: Drive + Gallery + Vault. */
    val totalStorageUsed: StateFlow<Long> = cloudUsageRepository.usage.map { it.totalBytes }
        .retryWhen { error, attempt ->
            if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
            com.awd.teledrive.core.CrashLog.record("home_storage_flow failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
            if (attempt >= com.awd.teledrive.data.repository.VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
            kotlinx.coroutines.delay(com.awd.teledrive.data.repository.VerificationPolicy.flowRetryBackoffMs(attempt))
            true
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val allFolders: StateFlow<List<DriveItem.Folder>> = driveRepository.getAllAvailableFolders()
        .retryWhen { error, attempt ->
            if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
            com.awd.teledrive.core.CrashLog.record("home_folders_flow failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
            if (attempt >= com.awd.teledrive.data.repository.VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
            kotlinx.coroutines.delay(com.awd.teledrive.data.repository.VerificationPolicy.flowRetryBackoffMs(attempt))
            true
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeTransfers: StateFlow<List<TransferInfo>> = transferRepository.transfers
        .map { map ->
            map.values.mapNotNull { info ->
                val state = com.awd.teledrive.data.repository.classifyTransferStatus(info.status)
                if (state == BatchItemState.ACTIVE_RUNNING || state == BatchItemState.ACTIVE_WAITING) {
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
    private val _uploadBannerResetTick = MutableStateFlow(0L)

    val uploadBatchSummary: StateFlow<TransferBatchSummary?> = combine(
        transferRepository.transfers,
        driveRepository.homeIncomingUploads,
        authRepository.activeSlotId,
        _uploadBannerResetTick
    ) { transfersMap, incomingList, rawSlot, _ ->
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
            val state = com.awd.teledrive.data.repository.classifyTransferStatus(info.status)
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
                HomeIncomingPhase.LOCKING,
                HomeIncomingPhase.CONFIRMING -> BatchItemState.ACTIVE_RUNNING
                HomeIncomingPhase.WAITING -> BatchItemState.ACTIVE_WAITING
                HomeIncomingPhase.UNCONFIRMED -> BatchItemState.UNCONFIRMED
                HomeIncomingPhase.COMPLETED -> BatchItemState.COMPLETED
                HomeIncomingPhase.FAILED -> BatchItemState.FAILED
                HomeIncomingPhase.CANCELLED -> BatchItemState.CANCELLED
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

    val downloadBatchSummary: StateFlow<TransferBatchSummary?> = combine(
        transferRepository.transfers,
        transferRepository.operationProgressStore.operations
    ) { transfersMap, opSnapshots ->
        val aliases = transferRepository.migrationAliasesSnapshot()
        val items = ArrayList<BatchTrackableItem>()
        for ((mapKey, info) in transfersMap) {
            if (!info.isDownload) continue
            val rawKey = info.remoteUniqueId.ifBlank { mapKey }
            val state = com.awd.teledrive.data.repository.classifyTransferStatus(info.status)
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
        val tracked = downloadBatchTracker.update(items, aliases)
        if (tracked != null) {
            tracked
        } else {
            val prepSnap = opSnapshots.values.firstOrNull {
                it.kind == com.awd.teledrive.data.repository.OperationKind.DOWNLOAD &&
                    it.phase == com.awd.teledrive.data.repository.OperationPhase.PREPARING
            }
            if (prepSnap != null) {
                TransferBatchSummary(
                    isDownload = true,
                    completedCount = 0,
                    totalCount = prepSnap.preparingScannedCount,
                    activeCount = 1,
                    runningCount = 1,
                    transferredBytes = 0L,
                    totalBytes = 0L,
                    progressFraction = 0f,
                    singleFileName = prepSnap.destLabel.ifBlank { null },
                    isIndeterminate = true,
                    isTerminal = false,
                    terminalPhase = com.awd.teledrive.data.repository.OperationPhase.PREPARING
                )
            } else null
        }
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
        .paceBackgroundOpsForUi(minIntervalMs = 300L)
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
            _navState,
            _searchQuery,
            _sortOrder,
            _sortAscending,
            _filterType,
            driveRepository.getSavedMessagesChatIdFlow(),
            _listReloadTrigger
        )
    ) { arr ->
        val nav = arr[0] as FolderNavState
        val section = nav.section
        val folderId = nav.folderId
        val virtualId = nav.virtualFolderId
        val query = arr[1] as String
        val order = arr[2] as SortOrder
        val ascending = arr[3] as Boolean
        val filter = arr[4] as FilterType

        val activeSlot = authRepository.activeSlotId.value.ifBlank { "default" }
        val savedChatId = arr[5] as Long
        val contentKey = folderContentKey(section, folderId, virtualId)
        val cacheKey = if (query.isBlank()) {
            "$activeSlot|$contentKey|${order.name}|$ascending|${filter.name}"
        } else null
        val cachedSnapshot = cacheKey?.let { folderContentCache.get(it) }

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

        val liveFlow = baseFlow.map { allItems ->
            val built = buildSortedFolderContent(
                key = contentKey,
                allItems = allItems,
                section = section,
                order = order,
                ascending = ascending,
                filter = filter
            )
            if (cacheKey != null) {
                folderContentCache.put(cacheKey, built)
            }
            if (_listLoadError.value != null) _listLoadError.value = null
            built
        }

        if (cachedSnapshot != null) {
            kotlinx.coroutines.flow.flow {
                emit(cachedSnapshot)
                liveFlow.collect { emit(it) }
            }
        } else {
            liveFlow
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
            _navState,
            _searchQuery,
            _filterType,
            driveRepository.getSavedMessagesChatIdFlow(),
            folderContent
        )
    ) { arr ->
        @Suppress("UNCHECKED_CAST")
        val uploads = arr[0] as List<HomeIncomingUpload>
        val slot = arr[1] as String
        val nav = arr[2] as FolderNavState
        val section = nav.section
        val folderId = nav.folderId
        val virtualId = nav.virtualFolderId
        val query = arr[3] as String
        val filter = arr[4] as FilterType
        val savedChatId = arr[5] as Long
        val content = arr[6] as? FolderContent

        if (section != HomeSection.HOME || uploads.isEmpty()) return@combine emptyList()

        val realFiles = content?.files.orEmpty()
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
            transferRepository.cancelAllUploadsEvents.collect {
                uploadBatchTracker.reset()
                _uploadBannerResetTick.value = System.nanoTime()
            }
        }
        viewModelScope.launch {
            authRepository.activeSlotId.collect { slot ->
                if (slot != lastObservedSlot) {
                    lastObservedSlot = slot
                    folderContentCache.clear()
                    _navState.value = FolderNavState()
                    _searchQuery.value = ""
                    _filterType.value = FilterType.ALL
                    uploadBatchTracker.reset()
                    _uploadBannerResetTick.value = System.nanoTime()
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
        val current = _navState.value
        val resetFolder = section != HomeSection.HOME || current.section == HomeSection.OFFLINE
        _navState.value = if (resetFolder) {
            FolderNavState(section = section, folderId = null, virtualFolderId = "0", folderName = null)
        } else {
            current.copy(section = section)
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
        uploadBatchTracker.reset()
        _uploadBannerResetTick.value = System.nanoTime()
        transferRepository.cancelAllUploads()
        driveRepository.cancelAllHomeUploads()
    }

    fun cancelAllDownloads() {
        transferRepository.cancelAllDownloads()
    }

    fun createManualCloudBackup() {
        driveRepository.createManualCloudBackup()
    }

    fun navigateToFolder(folderId: Long?, virtualId: String?, folderName: String?) {
        val current = _navState.value
        val stayingInOffline = current.section == HomeSection.OFFLINE
        val targetSection = if (stayingInOffline) HomeSection.OFFLINE else HomeSection.HOME
        val previousFolderId = current.folderId
        _navState.value = FolderNavState(
            section = targetSection,
            folderId = folderId,
            virtualFolderId = virtualId ?: "0",
            folderName = folderName
        )
        if (!stayingInOffline && folderId != previousFolderId) {
            fetchItems()
        }
    }

    fun navigateBack() {
        val current = _navState.value
        if (current.section == HomeSection.OFFLINE) {
            val target = OfflineHierarchyHelper.resolveOfflineBackTarget(
                currentFolderId = current.folderId,
                currentVirtualFolderId = current.virtualFolderId,
                allFolders = allFolders.value
            )
            _navState.value = if (target != null) {
                FolderNavState(
                    section = HomeSection.OFFLINE,
                    folderId = target.folderId,
                    virtualFolderId = target.virtualFolderId,
                    folderName = target.folderName
                )
            } else {
                FolderNavState()
            }
            return
        }
        if (current.section != HomeSection.HOME) {
            _navState.value = current.copy(section = HomeSection.HOME)
            return
        }
        if (current.virtualFolderId != "0") {
            val parentId = driveRepository.getParentVirtualId(current.virtualFolderId)
            val parentName = if (parentId != "0") {
                driveRepository.getVirtualFolderName(parentId)
            } else if (current.folderId != null) {
                allFolders.value.find { !it.isVirtual && it.telegramChatId == current.folderId }?.name
            } else {
                null
            }
            navigateToFolder(current.folderId, parentId, parentName)
        } else if (current.folderId != null) {
            navigateToFolder(null, "0", null)
        }
    }

    fun createFolder(name: String, isVirtual: Boolean = true, isSecure: Boolean = false) {
        val nav = _navState.value
        viewModelScope.launch {
            if (isSecure) {
                driveRepository.createSecureFolder(name)
            } else if (isVirtual) {
                val parentId = if (nav.virtualFolderId != "0") {
                    nav.virtualFolderId
                } else if (nav.folderId != null) {
                    nav.folderId.toString()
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
                if (nav.folderId == null && nav.virtualFolderId == "0") {
                    driveRepository.createFolder(name)
                } else {
                    val parentId = if (nav.virtualFolderId != "0") {
                        nav.virtualFolderId
                    } else {
                        nav.folderId?.toString() ?: "0"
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
        val targetFolderId = _navState.value.folderId
        fetchItemsJob?.cancel()
        fetchItemsJob = viewModelScope.launch {
            val hasLocalItems = !folderContent.value?.items.isNullOrEmpty()
            if (!hasLocalItems) {
                _isInitialLoading.value = true
            } else if (forceRefresh) {
                _isRefreshing.value = true
            }
            _isSyncingMetadata.value = true

            driveRepository.fetchFiles(targetFolderId, forceRefresh = forceRefresh)

            if (targetFolderId == null && !hasLocalItems) {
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
        val nav = _navState.value
        val chatId = if (destination == null) nav.folderId
            else destination.targetChatId.takeUnless { destination.isRoot || it == 0L }
        val virtualId = when {
            destination == null -> nav.virtualFolderId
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

    fun checkIncomingUpload(incomingId: String) {
        driveRepository.checkHomeIncomingUpload(incomingId)
    }

    fun uploadAgainIncomingUpload(incomingId: String) {
        driveRepository.retryHomeIncomingUpload(incomingId, forceAfterVerifiedAbsent = true)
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

    private fun invalidateCacheForDelete(clearAll: Boolean = false) {
        if (clearAll) {
            folderContentCache.clear()
            return
        }
        val nav = _navState.value
        val curKey = folderContentKey(nav.section, nav.folderId, nav.virtualFolderId)
        folderContentCache.evictMatching { key ->
            key == curKey || key.startsWith("${HomeSection.TRASH.name}_") || key.startsWith("${HomeSection.HOME.name}_root_")
        }
    }

    fun deleteItems(itemsToDelete: List<DriveItem>) {
        invalidateCacheForDelete()
        viewModelScope.launch {
            driveRepository.moveToTrash(itemsToDelete)
        }
    }

    fun permanentlyDeleteItems(itemsToDelete: List<DriveItem>) {
        invalidateCacheForDelete()
        viewModelScope.launch {
            driveRepository.permanentlyDeleteItems(itemsToDelete)
        }
    }

    fun restoreItemsFromTrash(itemsToRestore: List<DriveItem>) {
        invalidateCacheForDelete(clearAll = true)
        viewModelScope.launch {
            driveRepository.restoreFromTrash(itemsToRestore)
        }
    }

    fun emptyTrash() {
        invalidateCacheForDelete(clearAll = true)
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
        val fromChatId = _navState.value.folderId ?: driveRepository.getSavedMessagesChatId()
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

/** Atomic folder navigation state so changing section/folder/virtualId triggers a single Flow reload. */
data class FolderNavState(
    val section: HomeSection = HomeSection.HOME,
    val folderId: Long? = null,
    val virtualFolderId: String = "0",
    val folderName: String? = null
)

/**
 * The items on screen, with pre-split [folders] and [files] computed off the main thread
 * so Compose never scans thousands of items with `filterIsInstance` during composition.
 */
data class FolderContent(
    val key: String,
    val items: List<DriveItem>,
    val folders: List<DriveItem.Folder> = items.filterIsInstance<DriveItem.Folder>(),
    val files: List<DriveItem.File> = items.filterIsInstance<DriveItem.File>()
)

fun folderContentKey(section: HomeSection, folderId: Long?, virtualId: String): String =
    "${section.name}_${folderId ?: "root"}_$virtualId"

/**
 * Triple-capped thread-safe LRU cache of recent [FolderContent] snapshots for instant Back
 * navigation without letting heavy browsing across 2,663-file folders or 2,964-item Trash
 * bloat the 256 MB Android heap.
 */
class FolderContentLruCache(
    private val maxEntries: Int = 12,
    private val maxTotalItems: Int = 4_000,
    private val maxEstimatedBytes: Long = 4L * 1024L * 1024L
) {
    private data class CachedEntry(
        val content: FolderContent,
        val itemCount: Int,
        val estimatedBytes: Long
    )

    private val map = LinkedHashMap<String, CachedEntry>(maxEntries.coerceAtLeast(1) + 1, 0.75f, true)
    private var currentTotalItems: Int = 0
    private var currentTotalBytes: Long = 0L

    @Synchronized
    fun get(key: String): FolderContent? = map[key]?.content

    @Synchronized
    fun put(key: String, value: FolderContent) {
        val count = value.items.size
        val bytes = estimateBytes(value)
        removeLocked(key)
        // Skip caching single giant snapshots that exceed the item or byte budget.
        if (count > maxTotalItems || bytes > maxEstimatedBytes) return
        map[key] = CachedEntry(value, count, bytes)
        currentTotalItems += count
        currentTotalBytes += bytes
        trimToBudgetLocked()
    }

    @Synchronized
    fun evictMatching(predicate: (String) -> Boolean) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (predicate(e.key)) {
                currentTotalItems = (currentTotalItems - e.value.itemCount).coerceAtLeast(0)
                currentTotalBytes = (currentTotalBytes - e.value.estimatedBytes).coerceAtLeast(0L)
                it.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentTotalItems = 0
        currentTotalBytes = 0L
    }

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun totalItems(): Int = currentTotalItems

    @Synchronized
    fun totalEstimatedBytes(): Long = currentTotalBytes

    private fun removeLocked(key: String) {
        val removed = map.remove(key) ?: return
        currentTotalItems = (currentTotalItems - removed.itemCount).coerceAtLeast(0)
        currentTotalBytes = (currentTotalBytes - removed.estimatedBytes).coerceAtLeast(0L)
    }

    private fun trimToBudgetLocked() {
        val it = map.entries.iterator()
        while (it.hasNext() &&
            (map.size > maxEntries || currentTotalItems > maxTotalItems || currentTotalBytes > maxEstimatedBytes)
        ) {
            val eldest = it.next()
            currentTotalItems = (currentTotalItems - eldest.value.itemCount).coerceAtLeast(0)
            currentTotalBytes = (currentTotalBytes - eldest.value.estimatedBytes).coerceAtLeast(0L)
            it.remove()
        }
    }

    companion object {
        fun estimateBytes(content: FolderContent): Long {
            var bytes = 256L + content.key.length * 2L
            for (item in content.items) {
                bytes += when (item) {
                    is DriveItem.File -> 320L +
                        (item.name.length +
                            item.mimeType.length +
                            (item.thumbnailPath?.length ?: 0) +
                            (item.localPath?.length ?: 0) +
                            item.remoteUniqueId.length +
                            (item.splitGroupId?.length ?: 0) +
                            (item.virtualParentId?.length ?: 0) +
                            (item.offlinePath?.length ?: 0)) * 2L
                    is DriveItem.Folder -> 256L +
                        (item.name.length +
                            (item.virtualId?.length ?: 0) +
                            (item.virtualParentId?.length ?: 0) +
                            (item.colorHex?.length ?: 0)) * 2L
                }
            }
            return bytes
        }
    }
}

/**
 * Pure off-main builder that filters, partitions, sorts (using zero-allocation [String.CASE_INSENSITIVE_ORDER]),
 * deduplicates, and pre-splits [FolderContent.folders] and [FolderContent.files].
 */
fun buildSortedFolderContent(
    key: String,
    allItems: List<DriveItem>,
    section: HomeSection,
    order: SortOrder,
    ascending: Boolean,
    filter: FilterType
): FolderContent {
    val folders = ArrayList<DriveItem.Folder>()
    val files = ArrayList<DriveItem.File>()
    for (item in allItems) {
        when (item) {
            is DriveItem.Folder -> {
                if (!item.isSecure && filter == FilterType.ALL) folders.add(item)
            }
            is DriveItem.File -> {
                val matches = when (filter) {
                    FilterType.ALL -> true
                    FilterType.PHOTOS -> item.mimeType.startsWith("image/")
                    FilterType.VIDEOS -> item.mimeType.startsWith("video/")
                    FilterType.AUDIO -> item.mimeType.startsWith("audio/")
                    FilterType.DOCUMENTS -> !item.mimeType.startsWith("image/") &&
                        !item.mimeType.startsWith("video/") &&
                        !item.mimeType.startsWith("audio/") &&
                        !item.isApkFile()
                    FilterType.APKS -> item.isApkFile()
                }
                if (matches) files.add(item)
            }
        }
    }

    val folderComparator: Comparator<DriveItem.Folder> = when (order) {
        SortOrder.NAME -> if (ascending) {
            compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        } else {
            compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.name }
        }
        SortOrder.SIZE -> if (ascending) {
            compareBy { it.totalSize }
        } else {
            compareByDescending { it.totalSize }
        }
        SortOrder.DATE -> if (section == HomeSection.TRASH) {
            if (ascending) compareBy { it.trashedAt ?: it.createdAt }
            else compareByDescending { it.trashedAt ?: it.createdAt }
        } else {
            if (ascending) compareBy { it.createdAt.takeIf { ts -> ts > 0L } ?: it.id }
            else compareByDescending { it.createdAt.takeIf { ts -> ts > 0L } ?: it.id }
        }
    }

    val fileComparator: Comparator<DriveItem.File> = when (order) {
        SortOrder.NAME -> if (ascending) {
            compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        } else {
            compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.name }
        }
        SortOrder.DATE -> if (section == HomeSection.TRASH) {
            if (ascending) {
                compareBy<DriveItem.File> { it.trashedAt ?: it.createdAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.id }
            } else {
                compareByDescending<DriveItem.File> { it.trashedAt ?: it.createdAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenByDescending { it.id }
            }
        } else {
            if (ascending) {
                compareBy<DriveItem.File> { it.createdAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.id }
            } else {
                compareByDescending<DriveItem.File> { it.createdAt }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenByDescending { it.id }
            }
        }
        SortOrder.SIZE -> if (ascending) {
            compareBy { it.size }
        } else {
            compareByDescending { it.size }
        }
    }

    folders.sortWith(folderComparator)
    files.sortWith(fileComparator)

    val seenKeys = HashSet<String>(folders.size + files.size)
    val uniqueFolders = ArrayList<DriveItem.Folder>(folders.size)
    for (f in folders) {
        if (seenKeys.add(f.uniqueKey)) uniqueFolders.add(f)
    }
    val uniqueFiles = ArrayList<DriveItem.File>(files.size)
    for (f in files) {
        if (seenKeys.add(f.uniqueKey)) uniqueFiles.add(f)
    }
    val combined = ArrayList<DriveItem>(uniqueFolders.size + uniqueFiles.size)
    combined.addAll(uniqueFolders)
    combined.addAll(uniqueFiles)
    return FolderContent(
        key = key,
        items = combined,
        folders = uniqueFolders,
        files = uniqueFiles
    )
}

/**
 * Throttles UI emissions for active move/copy banners so per-item ticks do not recompose HomeScreen
 * dozens of times per second while copy/move engine behavior remains 100% untouched.
 * Emits immediately when active job IDs, count, or phase changes, and paces intermediate ticks.
 */
fun kotlinx.coroutines.flow.Flow<List<TransferRepository.BackgroundOpProgress>>.paceBackgroundOpsForUi(
    minIntervalMs: Long = 300L,
    clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
): kotlinx.coroutines.flow.Flow<List<TransferRepository.BackgroundOpProgress>> = kotlinx.coroutines.flow.channelFlow {
    var lastSentAt = 0L
    var lastSignature: List<String>? = null
    var pending: List<TransferRepository.BackgroundOpProgress>? = null
    var pendingJob: kotlinx.coroutines.Job? = null
    val lock = kotlinx.coroutines.sync.Mutex()

    fun structuralSignature(list: List<TransferRepository.BackgroundOpProgress>): List<String> =
        list.map {
            "${it.opId}:${it.kind.name}:${it.phase.name}:${it.completed}:${it.total}:${it.skippedCount}:${it.failedCount}:${it.isIndeterminate}:${it.waitingForNetwork}:${it.waitingFloodSec}:${it.waitingCoolDownSec}:${it.waitingTelegramPacing}"
        }

    collect { current ->
        lock.withLock {
            val now = clockMs()
            val sig = structuralSignature(current)
            val isStructuralChange = lastSignature == null || sig != lastSignature
            val elapsed = now - lastSentAt
            if (isStructuralChange || elapsed >= minIntervalMs) {
                pendingJob?.cancel()
                pendingJob = null
                pending = null
                lastSignature = sig
                lastSentAt = now
                send(current)
            } else {
                pending = current
                if (pendingJob == null || pendingJob?.isActive != true) {
                    val waitMs = (minIntervalMs - elapsed).coerceAtLeast(16L)
                    pendingJob = launch {
                        kotlinx.coroutines.delay(waitMs)
                        lock.withLock {
                            val toEmit = pending ?: return@withLock
                            pending = null
                            lastSignature = structuralSignature(toEmit)
                            lastSentAt = clockMs()
                            send(toEmit)
                        }
                    }
                }
            }
        }
    }
    lock.withLock {
        pendingJob?.cancel()
        pending?.let { send(it) }
    }
}

/** Saved list/grid scroll positions per folder, and which folder's position is on screen now. */
class HomeScrollMemory {
    val positions = HashMap<String, Pair<Int, Int>>()
    var restoredKey: String? = null
}
