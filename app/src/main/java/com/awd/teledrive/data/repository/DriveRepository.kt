package com.awd.teledrive.data.repository

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.awd.teledrive.R
import com.awd.teledrive.core.CrashLog
import kotlinx.coroutines.flow.retryWhen
import com.awd.teledrive.core.utils.FileUtils
import com.awd.teledrive.core.utils.SafeFileName
import com.awd.teledrive.data.local.CursorWindowSafeReader
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.data.remote.TelegramClient
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream
import com.awd.teledrive.data.secure.EncryptionManager
import com.awd.teledrive.data.secure.MasterPasswordService
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.domain.model.CloudBackup
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.DriveRestoreStatus
import com.awd.teledrive.domain.model.FileMetadata
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ItemMarksLogic
import com.awd.teledrive.domain.model.ManifestStateLogic
import com.awd.teledrive.domain.model.ManifestVerificationSummary
import com.awd.teledrive.domain.model.MoveCopyDestination
import com.awd.teledrive.domain.model.SplitFileMaster
import com.awd.teledrive.domain.model.TeleDriveManifest
import com.awd.teledrive.domain.model.VirtualFolder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
class DriveRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val driveDao: DriveDao,
    private val encryptionManager: EncryptionManager,
    private val masterPasswordService: MasterPasswordService,
    private val secureSessionManager: SecureSessionManager,
    private val driveKeyRing: com.awd.teledrive.data.secure.DriveKeyRing,
    private val transferRepository: TransferRepository,
    private val settingsRepository: SettingsRepository,
    private val accountDatabaseManager: com.awd.teledrive.di.AccountDatabaseManager,
    private val gallerySettingsStore: com.awd.teledrive.gallery.GallerySettingsStore,
    private val homeIncomingUploadStore: HomeIncomingUploadStore,
    private val sharpPreviewManager: dagger.Lazy<SharpPreviewManager>,
    private val telegramSendGate: TelegramSendGate,
    @param:ApplicationContext private val context: Context
) {
    private val repoExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("DriveRepo", "Unhandled repository coroutine error: ${throwable.message}", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + repoExceptionHandler)
    private val splitUploadMutex = kotlinx.coroutines.sync.Mutex()
    /**
     * Flat staging semaphores (T-UPLOAD-01 Fault 2 fix): acquired ONLY for local URI-to-cache copy
     * and released immediately before awaiting queue handoff or TDLib upload. Eliminates the nested
     * semaphore deadlock where staging permits could be wedged across stalled uploads.
     */
    private val uriStagingSemaphore = kotlinx.coroutines.sync.Semaphore(3)
    private val bigStagingSemaphore = kotlinx.coroutines.sync.Semaphore(1)
    private val uploadOrderSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var pendingManifestSaveJob: kotlinx.coroutines.Job? = null
    private val activeStagingCancels = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Unit>>()
    private val activeStagingJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    /** Incoming IDs cancelled by the user (closes the cancel gap between staging end and transfer key bind, B19). */
    private val cancelledIncomingIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Upload job keys permanently cancelled by the user; never resumed on reconnect/relaunch (T-UPLOAD-01). */
    private val permanentlyCancelledJobKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Persisted read URI grants taken for picked uploads, released on finish/cancel (B7). */
    private val persistedUploadUris = java.util.concurrent.ConcurrentHashMap<String, android.net.Uri>()
    private val homeUploadStagingHoldKey = "home_upload_staging"
    val homeIncomingUploads: kotlinx.coroutines.flow.StateFlow<List<HomeIncomingUpload>>
        get() = homeIncomingUploadStore.uploads
    /** Journal of big uploads in parts (on disk, so an interrupted upload can continue). */
    private val splitJobStore by lazy { SplitUploadStore(java.io.File(context.noBackupFilesDir, "split_jobs")) }
    /** Journals of small uploads, so an upload cut off by Android closing the app continues (3.15.0). */
    private val uploadJobStore by lazy { UploadJobStore(java.io.File(context.noBackupFilesDir, "upload_jobs")) }
    /** Durable journals for Home Drive Move & Copy batches (survive app kill / network drop). */
    private val moveCopyJobStore by lazy { MoveCopyJobStore(java.io.File(context.noBackupFilesDir, "move_copy_jobs")) }
    /** Atomic per-slot first-frame folder count/size cache (zero-flash cold start, no Room schema change). */
    private val folderStatsCacheStore by lazy { FolderStatsCacheStore(java.io.File(context.noBackupFilesDir, "folder_stats_cache")) }
    private val moveCopyLaunchLock = Any()
    private val activeMoveCopyJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val activeMoveCopySlots = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val cancelledMoveCopyJobIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val moveCopyCallbacks = java.util.concurrent.ConcurrentHashMap<String, (Int) -> Unit>()
    private val moveCopyJobMutexes = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    private val moveCopyDiagInitStats = java.util.concurrent.ConcurrentHashMap<String, Triple<Int, Int, Int>>()
    private val channelScanPrefetchCache = MoveCopyEngine.FifoBoundedMap<Pair<Long, Long>, TdApi.Message>(maxSize = 4_000)
    private val moveCopySlotQueueMutexes = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    private val moveCopyConnectionFlow = MutableStateFlow(true)
    /** Upload journals that are queued or running in this process (never started twice). */
    private val runningUploadJobs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val processStartedAt = System.currentTimeMillis()
    private val activeSplitGroups: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val _splitStatus = MutableStateFlow<Map<String, SplitUploadStatus>>(emptyMap())
    private var savedMessagesChatId: Long = 0
    private val _savedMessagesChatIdFlow = MutableStateFlow(0L)
    fun getSavedMessagesChatIdFlow(): Flow<Long> = _savedMessagesChatIdFlow.asStateFlow()
    fun currentSavedMessagesChatId(): Long = savedMessagesChatId

    private val MANIFEST_PREFIX = "#TELEDRIVE_MANIFEST"
    private val MANIFEST_BACKUP_PREFIX = "#TELEDRIVE_MANIFEST_BACKUP_"
    private val MANIFEST_FILE_PREFIX = "teledrive_manifest_"
    private val MAX_MANIFEST_TEXT = 4000
    private val VFOLDER_META_PREFIX = "#TELEDRIVE_VFOLDER_DATA"
    private val FILE_META_PREFIX = "#TELEDRIVE_FILE_DATA"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** Bumped whenever the manifest changes. */
    private val _manifestVersion = MutableStateFlow(0L)
    /** Bumped ONLY when folder structure, deleted folders, folder trash marks, or split masters change. */
    private val _folderStructureVersion = MutableStateFlow(0L)
    // Every manifest change locks `manifestLock` (declared below), never the manifest object itself:
    // each change replaces that object, so locking it let two writers run at once and lose a change.
    @Volatile
    private var _currentManifestBacking = TeleDriveManifest(updatedAt = 0L)
    private var currentManifest: TeleDriveManifest
        get() = _currentManifestBacking
        set(value) {
            val prev = _currentManifestBacking
            _currentManifestBacking = value
            _manifestVersion.value = _manifestVersion.value + 1
            if (prev.virtualFolders !== value.virtualFolders ||
                prev.deletedFolderIds !== value.deletedFolderIds ||
                prev.trashedFolderIds !== value.trashedFolderIds ||
                prev.splitFileMasters !== value.splitFileMasters ||
                prev.secureFolderChatIds !== value.secureFolderChatIds
            ) {
                _folderStructureVersion.value = _folderStructureVersion.value + 1
            }
        }
    /** Updates only the cached stateChecksum on the same manifest snapshot without triggering reactive flows. */
    private fun updateManifestChecksumSilently(expected: TeleDriveManifest, checksum: String) {
        synchronized(manifestLock) {
            if (_currentManifestBacking === expected && _currentManifestBacking.stateChecksum != checksum) {
                _currentManifestBacking = _currentManifestBacking.copy(stateChecksum = checksum)
            }
        }
    }
    private var manifestMessageId: Long = 0
    /** True once this account's cloud manifest was read and verified in this process. Nothing is written or purged before that. */
    @Volatile private var cloudManifestLoaded = false
    @Volatile private var saveAfterLoadPending = false
    private var cloudSaveJob: kotlinx.coroutines.Job? = null
    private val pausedJobs = MutableStateFlow<List<MoveCopyJob>>(emptyList())
    val pausedMoves = pausedJobs.asStateFlow()
    private val skippedSplits = MutableStateFlow<List<String>>(emptyList())
    val splitNotices = skippedSplits.asStateFlow()
    private val _channelDeleteOffer = MutableStateFlow<ChannelDeleteOffer?>(null)
    val channelDeleteOffer: StateFlow<ChannelDeleteOffer?> = _channelDeleteOffer.asStateFlow()
    private val _lastDeleteOutcome = MutableStateFlow<DeleteOutcome?>(null)
    val lastDeleteOutcome: StateFlow<DeleteOutcome?> = _lastDeleteOutcome.asStateFlow()
    fun clearDeleteOutcome() { _lastDeleteOutcome.value = null }
    private val activeManifestUploadFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val inFlightDeleteKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var corruptManifestIdsToPrune: Set<Long> = emptySet()
    @Volatile private var recoveredFoldersCleanedSlot: String? = null
    private val manifestFileStore by lazy { com.awd.teledrive.data.local.ManifestFileStore(context, json) }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val manifestDiskDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val manifestSaveSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val localManifestCoalescer by lazy {
        LocalManifestSaveCoalescer(
            scope = scope,
            dispatcher = manifestDiskDispatcher,
            coalesceDelayMs = 150L
        ) { slot, seq, snap ->
            manifestFileStore.saveIfLatest(slot, seq, snap)
        }
    }
    private data class SlotLiveFolderStats(
        val slot: String,
        val index: AggregateFolderStatsIndex
    )

    @Volatile private var lastDeleteMutationAtMs: Long = 0L
    @Volatile private var latestFolderStatsIndex: FolderStatsLookup? = null
    @Volatile private var latestLiveFolderStats: SlotLiveFolderStats? = null
    @Volatile private var cachedFolderStatsLookup: CachedFolderStatsLookup? = null
    private var folderStatsCachePersistJob: kotlinx.coroutines.Job? = null

    private fun getCachedFolderStatsForSlot(slot: String): CachedFolderStatsLookup? {
        val clean = slot.ifBlank { "default" }
        cachedFolderStatsLookup?.takeIf { it.slot == clean }?.let { return it }
        val loaded = folderStatsCacheStore.load(clean)
        if (loaded != null) {
            cachedFolderStatsLookup = loaded
        }
        return loaded
    }

    private fun schedulePersistFolderStatsCache(
        slot: String,
        allFolders: List<DriveItemEntity>,
        stats: AggregateFolderStatsIndex
    ) {
        val clean = slot.ifBlank { "default" }
        val snapshot = FolderStatsCacheStore.buildSnapshotFromIndex(allFolders, stats)
        cachedFolderStatsLookup = CachedFolderStatsLookup(clean, snapshot)
        folderStatsCachePersistJob?.cancel()
        folderStatsCachePersistJob = scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(250L)
            folderStatsCacheStore.save(clean, snapshot)
        }
    }

    private val trashMutex = kotlinx.coroutines.sync.Mutex()
    private val manifestLock = Any()
    private val cloudManifestFetchMutex = kotlinx.coroutines.sync.Mutex()
    private val _restoreStatus = MutableStateFlow<DriveRestoreStatus>(DriveRestoreStatus.Idle)
    val restoreStatus: StateFlow<DriveRestoreStatus> = _restoreStatus.asStateFlow()
    @Volatile private var readPrimaryManifestFileIds: Set<Long> = emptySet()
    @Volatile private var readPrimaryTextManifestIds: Set<Long> = emptySet()
    private val lastVerified = MutableStateFlow(0L)
    val lastVerifiedAtMs = lastVerified.asStateFlow()
    private val verificationDetail = MutableStateFlow("")
    val driveStateDetail = verificationDetail.asStateFlow()
    private val foreground = MutableStateFlow(false)
    private val retryWake = MutableStateFlow(0L)
    @Volatile private var verificationCycle = 0L
    @Volatile private var verifiedElapsed = 0L
    @Volatile private var cachedPrimary: Pair<PrimaryFile, TeleDriveManifest>? = null
    @Volatile private var mergedFiles: List<PrimaryFile> = emptyList()
    private var folderPrefetchJob: kotlinx.coroutines.Job? = null

    fun setDriveForeground(visible: Boolean) {
        foreground.value = visible
    }

    @Volatile private var manifestRetryJob: kotlinx.coroutines.Job? = null
    @Volatile private var manifestRetryAttempt: Int = 0
    @Volatile private var wasFreshInstallSession: Boolean = false
    @Volatile private var vfolderPrefetchComplete: Boolean = false
    @Volatile private var autoBackupJob: kotlinx.coroutines.Job? = null
    private val pendingDiscoveredManifestFileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    /**
     * True once, in this app run, the cloud manifest was read and Saved Messages (where every
     * virtual folder's data lives) was read to its end. Only then is a folder that is still unknown
     * really missing; before that it may simply not be read yet.
     */
    @Volatile private var driveStructureComplete = false
    @Volatile private var savedMessagesHistoryComplete = false
    private val manifestPrefs: android.content.SharedPreferences
        get() {
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val prefName = if (slot == "default") "teledrive_manifest_store" else "teledrive_manifest_store_$slot"
            return context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        }
    private val _folderColorVersion = MutableStateFlow(0L)
    private data class PendingSendMeta(
        val fileName: String,
        val virtualFolderId: String,
        val isEncrypted: Boolean,
        val thumbnailPath: String?,
        val localPath: String?,
        val handledByCaller: Boolean = false,
        val originalTimestamp: Long = 0L
    )

    private fun activeSlot() = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
    private val pendingMessageSends = java.util.concurrent.ConcurrentHashMap<SendKey, kotlinx.coroutines.CompletableDeferred<TdApi.Message?>>()
    private val completedMessageSends = MoveCopyEngine.FifoBoundedMap<SendKey, TdApi.Message>(500) { key -> pendingMessageSends.containsKey(key) }
    private val failedMessageSends = MoveCopyEngine.FifoBoundedMap<SendKey, Boolean>(500) { key -> pendingMessageSends.containsKey(key) }
    /** Why a send failed (kept briefly so the uploader can honour a Telegram flood wait). */
    private val failedSendErrors = MoveCopyEngine.FifoBoundedMap<SendKey, TdApi.Error>(500) { key -> pendingMessageSends.containsKey(key) }
    /** TDLib is connected to Telegram (a stalled upload only counts while it is). */
    @Volatile private var tdConnectionReady = true
    /** Keyed by (slot, chatId, messageId) with FIFO eviction that never evicts an actively awaited send. */
    private val pendingSendMetaMap = MoveCopyEngine.FifoBoundedMap<SendKey, PendingSendMeta>(2_000) { key -> pendingMessageSends.containsKey(key) }
    private val recentlyCreatedMessageIds = java.util.concurrent.ConcurrentHashMap<Pair<Long, Long>, Long>()
    /** Last forced folder read after a missed send result, per chat (see [awaitSendOutcome]). */
    private val missedSendRefreshAtMs = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val pendingOfflineDownloads = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>() // remoteUniqueId -> (messageId, chatId)
    private val completedFilePathCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingPathUpdates = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pathFlushMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var pathFlushJob: kotlinx.coroutines.Job? = null
    private val folderColorCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val offlineFileExistsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Boolean>>()
    private val lastChatFetchTimeMs = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile
    private var lastFullSyncTimeMs: Long = 0L
    @Volatile
    private var virtualFolderSyncJob: kotlinx.coroutines.Job? = null
    private val liveFileUploadBytes = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Pair<Long, Long>>() // (slot, fileId) -> (uploaded, total)
    /** Remote uniqueId (e.g. AgAD...) observed on UpdateFile for active uploads, used to reconcile 404 confirmations (T-UPLOAD-03). */
    private val liveFileUploadUniqueIds = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, String>()
    /** Highest confirmed server messageId seen per (slot, chatId), used as monotonic floor during reconcile (T-UPLOAD-03). */
    private val maxConfirmedMsgIdByChat = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, Long>()
    /** Queue timestamp + whether pendingMessageSends had an active waiter for lag diagnostics (T-UPLOAD-03). */
    private val sendResultQueuedMeta = java.util.concurrent.ConcurrentHashMap<SendKey, Pair<Long, Boolean>>()
    private val liveFileDownloadBytes = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Pair<Long, Long>>() // (slot, fileId) -> (downloaded, total)
    private val activeSyncUploads = java.util.concurrent.ConcurrentHashMap<String, Pair<SendKey, Int>>()
    private val activeSyncDownloadFileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    // Files the user opened, downloaded, synced or kept offline. Sharp grid previews never delete these.
    private val userRequestedFileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    private val _optimisticFolders = MutableStateFlow<List<OptimisticHomeFolder>>(emptyList())
    val optimisticFolders: StateFlow<List<OptimisticHomeFolder>> = _optimisticFolders.asStateFlow()

    fun onRealFoldersObserved(slot: String, realFolders: List<DriveItem.Folder>) {
        if (_optimisticFolders.value.isEmpty() || realFolders.isEmpty()) return
        _optimisticFolders.update { current ->
            OptimisticHomeFolderMerger.pruneConfirmed(current, slot, realFolders)
        }
    }

    fun isUserRequestedFile(fileId: Int): Boolean = fileId in userRequestedFileIds

    /**
     * Forgets the local copy of a file that was downloaded only to build a sharp grid preview and
     * has been deleted again, so no screen tries to open a path that no longer exists.
     */
    suspend fun forgetTemporaryDownload(uniqueId: String) {
        if (uniqueId.isEmpty()) return
        pathFlushMutex.lock()
        try {
            pendingPathUpdates.remove(uniqueId)
            completedFilePathCache.remove(uniqueId)
            driveDao.updateLocalPathByUniqueId(uniqueId, null)
        } catch (e: Exception) {
            Log.w("DriveRepo", "forgetTemporaryDownload failed: ${e.message}")
        } finally {
            pathFlushMutex.unlock()
        }
    }

    companion object {
        const val TRASH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000L // 30 Days
        const val RECENT_WINDOW_MS = 7L * 24 * 60 * 60 * 1000L   // 7 Days
        /** How long an upload waits for Telegram's first answer before it fails (and the next one starts). */
        private const val SEND_ANSWER_TIMEOUT_MS = 120_000L
        /** Maximum time to wait for Android ContentResolver.openInputStream before failing cleanly instead of hanging at Waiting. */
        private const val STAGING_OPEN_TIMEOUT_MS = 20_000L
        /** Maximum time a single read() from a picker URI stream may stall before failing cleanly. */
        private const val STAGING_READ_TIMEOUT_MS = 25_000L
        /** A send whose file moved no byte this long (while connected) is stalled (3.17.8). */
        private const val UPLOAD_STALL_MS = 3 * 60_000L
        /** Telegram flood waits honoured per upload before it fails, each at most [MAX_FLOOD_WAIT_SEC]. */
        private const val MAX_FLOOD_WAITS = 10
        private const val MAX_FLOOD_WAIT_SEC = 15 * 60
        /** Tries of an interrupted small upload (app closed, failed send) before its journal is dropped. */
        private const val UPLOAD_JOB_MAX_ATTEMPTS = 5
        private const val SPLIT_PART_RETRIES = 3
        private const val SPLIT_RETRY_DELAY_MS = 30_000L
        /** A part download that has not moved for this long is started again. */
        private const val PART_STALL_MS = 3 * 60_000L
        private const val PART_DOWNLOAD_TRIES = 3
        /** How long a move/copy waits for Telegram to confirm the new message before it leaves the original alone. */
        private const val MOVE_CONFIRM_TIMEOUT_MS = 180_000L
        /** A folder move reads at most this many pages of 100 messages (100,000 messages). */
        private const val FOLDER_MOVE_MAX_PAGES = 1_000
        /** How long a permanent delete waits for Telegram before it counts as not done. */
        private const val DELETE_ANSWER_TIMEOUT_MS = 60_000L
        /** G1 Option A: commit confirmed permanent delete progress per ~250 items. */
        private const val EMPTY_TRASH_CHUNK_SIZE = 250
        /**
         * Descriptions of new folder channels. They keep the old name "TeleNest" in brackets because
         * app versions before the rename (3.13.1 and older) only list channels whose description
         * contains "TeleNest" or "TeleDrive"; without it those phones would hide new folders.
         */
        private const val DRIVE_FOLDER_DESCRIPTION = "TeleEndless Folder (TeleNest)"
        private const val SECURE_FOLDER_DESCRIPTION = "TeleEndless Secure Folder (TeleNest)"
    }

    private fun schedulePathUpdatesFlush() {
        if (pathFlushJob?.isActive == true) return
        pathFlushJob = scope.launch {
            kotlinx.coroutines.delay(180L)
            flushPendingPathUpdatesNow()
        }
    }

    private suspend fun flushPendingPathUpdatesNow() {
        if (pendingPathUpdates.isEmpty()) return
        pathFlushMutex.lock()
        try {
            if (pendingPathUpdates.isEmpty()) return
            val snapshot = HashMap(pendingPathUpdates)
            snapshot.keys.forEach { key -> pendingPathUpdates.remove(key, snapshot[key]) }
            if (snapshot.isNotEmpty()) {
                driveDao.updateFileAndThumbnailPathsBatch(snapshot)
            }
        } catch (e: Exception) {
            Log.w("DriveRepo", "Batch path update error: ${e.message}")
        } finally {
            pathFlushMutex.unlock()
        }
    }

    init {
        loadLocalManifest()
        scope.launch {
            cleanupRecoveredFoldersInDb()
            syncVirtualFoldersToDb()
            reconcileTrashStatesInDb()
            purgeExpiredTrashItems()
        }
        scope.launch {
            // Unfinished big uploads show as "paused" (not as broken files) until they continue.
            val loadedSplitJobs = runCatching { splitJobStore.loadAll() }.getOrDefault(emptyList())
            loadedSplitJobs.forEach {
                if (it.groupId !in _splitStatus.value) setSplitStatus(it.groupId, SplitUploadStatus(it.doneIds.size, it.partCount, it.totalSize, false))
                seedIncomingPlaceholderForSplitJob(it)
            }
            val loadedUploadJobs = runCatching { uploadJobStore.loadAll() }.getOrDefault(emptyList())
            loadedUploadJobs.forEach {
                seedIncomingPlaceholderForUploadJob(it)
            }
            // Sweep only unreferenced durable retry copies after journals & placeholders are loaded (A1).
            val referencedPaths = buildSet {
                loadedUploadJobs.forEach { add(it.sourcePath) }
                loadedSplitJobs.forEach { it.sourcePath?.let { p -> add(p) } }
            }
            homeIncomingUploadStore.sweepUnreferencedRetryDirs(referencedPaths)
            runCatching { moveCopyJobStore.orphanDirs().forEach { it.deleteRecursively() } }
            // Once the account is ready (Saved Messages known), unfinished big uploads and Move/Copy jobs continue.
            _savedMessagesChatIdFlow.collect { id -> if (id != 0L) resumeSplitUploads() }
        }
        scope.launch {
            transferRepository.cancelAllEvents.collect {
                cancelAllHomeUploads(stage = "cancel_all")
                activeMoveCopyJobs.keys.toList().forEach { cancelMoveCopyJob(it) }
            }
        }
        scope.launch {
            transferRepository.cancelAllUploadsEvents.collect {
                cancelAllHomeUploads(stage = "cancel_all_uploads")
            }
        }
        scope.launch {
            transferRepository.cancelBackgroundOpEvents.collect { opId ->
                if (activeMoveCopyJobs.containsKey(opId) || moveCopyJobStore.load(opId) != null) {
                    cancelMoveCopyJob(opId)
                }
            }
        }
        scope.launch {
            transferRepository.cancelTransferEvents.collect { cancelledKey ->
                val item = homeIncomingUploadStore.findByTransferKey(cancelledKey)
                    ?: if (cancelledKey.startsWith("split_lane_")) {
                        homeIncomingUploadStore.findBySplitGroup(cancelledKey.removePrefix("split_lane_"))
                    } else if (cancelledKey.startsWith("resume_")) {
                        homeIncomingUploadStore.findByJobKey(cancelledKey.removePrefix("resume_"))
                    } else null
                if (item != null) {
                    cancelHomeIncomingUpload(item.id, triggerTransferCancel = false)
                } else if (cancelledKey.startsWith("resume_")) {
                    val jobKey = cancelledKey.removePrefix("resume_")
                    permanentlyCancelledJobKeys.add(jobKey)
                    runCatching { uploadJobStore.delete(jobKey) }
                }
            }
        }
        scope.launch {
            var previousSlot = accountDatabaseManager.activeSlotId.value
            accountDatabaseManager.activeSlotId.collect { newSlot ->
                if (newSlot != previousSlot) {
                    previousSlot = newSlot
                    onAccountSlotSwitched()
                }
            }
        }
        scope.launch {
            telegramClient.allSlotFileUpdates
                .buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                .collect { (rawSlot, update) ->
                val slot = rawSlot.ifBlank { "default" }
                val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                val file = update.file
                val uniqueId = file.remote.uniqueId
                val path = file.local.path
                val totalExpected = maxOf(file.expectedSize, file.size)
                if (file.remote.isUploadingActive || file.remote.isUploadingCompleted || file.remote.uploadedSize > 0L) {
                    if (liveFileUploadBytes.size > 1000) {
                        liveFileUploadBytes.keys.take(liveFileUploadBytes.size - 500).forEach { liveFileUploadBytes.remove(it) }
                    }
                    liveFileUploadBytes[slot to file.id] = file.remote.uploadedSize to totalExpected
                    if (uniqueId.isNotEmpty()) {
                        if (liveFileUploadUniqueIds.size > 1000) {
                            liveFileUploadUniqueIds.keys.take(liveFileUploadUniqueIds.size - 500).forEach { liveFileUploadUniqueIds.remove(it) }
                        }
                        liveFileUploadUniqueIds[slot to file.id] = uniqueId
                    }
                }
                if (file.local.isDownloadingActive || file.local.isDownloadingCompleted || file.local.downloadedSize > 0L) {
                    if (liveFileDownloadBytes.size > 1000) {
                        liveFileDownloadBytes.keys.take(liveFileDownloadBytes.size - 500).forEach { liveFileDownloadBytes.remove(it) }
                    }
                    liveFileDownloadBytes[slot to file.id] = file.local.downloadedSize to totalExpected
                }
                if (slot == activeSlot && file.local.isDownloadingCompleted && uniqueId.isNotEmpty() && path.isNotEmpty()) {
                    if (completedFilePathCache[uniqueId] != path) {
                        completedFilePathCache[uniqueId] = path
                        pendingPathUpdates[uniqueId] = path
                        schedulePathUpdatesFlush()
                    }
                    val pendingOffline = pendingOfflineDownloads.remove(uniqueId)
                    if (pendingOffline != null) {
                        val (msgId, chatId) = pendingOffline
                        scope.launch { copyToOfflineStorage(msgId, chatId, path) }
                    }
                }
            }
        }
        // The send results are handled one after another by their own worker, so this collector
        // never holds up the shared TDLib update stream with database and manifest work (3.15.0).
        val sendResults = kotlinx.coroutines.channels.Channel<com.awd.teledrive.data.remote.SlotTdUpdate>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        scope.launch {
            telegramClient.slotUpdates.collect { event ->
                val update = event.update
                if (event.slotId != activeSlot() && update !is TdApi.UpdateMessageSendSucceeded &&
                    update !is TdApi.UpdateMessageSendFailed) return@collect
                when (update) {
                    is TdApi.UpdateMessageSendSucceeded -> {
                        // T-UPLOAD-03: Unblock awaiting upload/move/copy callers immediately (lock-free, <0.1ms)
                        // BEFORE Room/manifest/metadata persistence runs sequentially in sendResults.
                        val msg = update.message
                        val key = SendKey(event.slotId, msg.chatId, update.oldMessageId)
                        completedMessageSends[key] = msg
                        val hadWaiter = pendingMessageSends.remove(key)?.also { it.complete(msg) } != null
                        if (sendResultQueuedMeta.size > 1000) {
                            sendResultQueuedMeta.keys.take(sendResultQueuedMeta.size - 500).forEach { sendResultQueuedMeta.remove(it) }
                        }
                        sendResultQueuedMeta[key] = System.currentTimeMillis() to hadWaiter
                        recordConfirmedMessageId(event.slotId, msg.chatId, msg.id)
                        sendResults.trySend(event)
                    }
                    is TdApi.UpdateMessageSendFailed,
                    is TdApi.UpdateAuthorizationState -> sendResults.trySend(event)
                    is TdApi.UpdateConnectionState -> {
                        val wasReady = tdConnectionReady
                        tdConnectionReady = update.state is TdApi.ConnectionStateReady ||
                            update.state is TdApi.ConnectionStateUpdating
                        moveCopyConnectionFlow.value = tdConnectionReady
                        if (!wasReady && tdConnectionReady) {
                            retryWake.value++
                            resumeMoveCopyJobs()
                        }
                    }
                }
            }
        }
        scope.launch {
            for ((eventSlot, update) in sendResults) try {
                when (update) {
                    is TdApi.UpdateMessageSendSucceeded -> {
                        val msg = update.message
                        val oldId = update.oldMessageId
                        val key = SendKey(eventSlot, msg.chatId, oldId)
                        val sendMeta = pendingSendMetaMap.remove(key)
                        if (eventSlot != activeSlot()) {
                            pendingMessageSends.remove(key)?.complete(msg)
                            continue
                        }

                        val nowMs = System.currentTimeMillis()
                        if (recentlyCreatedMessageIds.size > 2000) {
                            val cutoff = nowMs - 5 * 60_000L
                            recentlyCreatedMessageIds.entries.removeIf { it.value < cutoff }
                        }

                        if (sendMeta?.handledByCaller == true) {
                            // Caller (Move/Copy or batch sync upload) persists final entity, prefs & manifest once itself.
                            // Unblock caller immediately before cleaning up the temporary pending row.
                            completedMessageSends[key] = msg
                            pendingMessageSends.remove(key)?.complete(msg)
                            recentlyCreatedMessageIds[msg.chatId to msg.id] = nowMs
                            driveDao.deleteItemCompletely(oldId, msg.chatId)
                            continue
                        }

                        val previousPendingEntity = driveDao.getItemById(oldId, msg.chatId)
                        driveDao.deleteItemCompletely(oldId, msg.chatId)

                        if (sendMeta != null) {
                            recentlyCreatedMessageIds[msg.chatId to msg.id] = nowMs
                            if (msg.chatId == savedMessagesChatId && savedMessagesChatId != 0L) {
                                synchronized(manifestLock) {
                                    val updatedMappings = currentManifest.fileMappings.toMutableMap()
                                    updatedMappings.remove(oldId.toString())
                                    updatedMappings[msg.id.toString()] = sendMeta.virtualFolderId
                                    currentManifest = currentManifest.copy(
                                        fileMappings = updatedMappings,
                                        updatedAt = nowMs / 1000
                                    )
                                }
                                scheduleSaveLocalManifest()
                            }
                        }

                        val mappedEntity = mapMessageToEntity(msg.chatId, msg)
                        var persistedEntity: DriveItemEntity? = null
                        if (mappedEntity != null) {
                            val resolvedVfId = sendMeta?.virtualFolderId
                                ?: previousPendingEntity?.virtualParentId
                                ?: mappedEntity.virtualParentId
                                ?: "0"
                            val resolvedName = sendMeta?.fileName?.takeIf { it.isNotBlank() }
                                ?: previousPendingEntity?.name?.takeIf { it.isNotBlank() }
                                ?: mappedEntity.name
                            val resolvedEncrypted = (sendMeta?.isEncrypted == true) ||
                                (previousPendingEntity?.isEncrypted == true) ||
                                mappedEntity.isEncrypted
                            val resolvedOrigTime = sendMeta?.originalTimestamp?.takeIf { it > 0L }
                                ?: previousPendingEntity?.createdAt?.takeIf { it > 0L }
                                ?: mappedEntity.createdAt
                            saveLocalFileMetadataBatch(msg.id, msg.chatId, resolvedName, resolvedVfId, resolvedOrigTime)
                            val finalEntity = mappedEntity.copy(
                                name = resolvedName,
                                virtualParentId = resolvedVfId,
                                isEncrypted = resolvedEncrypted,
                                createdAt = resolvedOrigTime,
                                thumbnailPath = mappedEntity.thumbnailPath ?: sendMeta?.thumbnailPath ?: previousPendingEntity?.thumbnailPath,
                                localPath = mappedEntity.localPath ?: sendMeta?.localPath ?: previousPendingEntity?.localPath
                            )
                            persistedEntity = finalEntity
                            driveDao.insertItemsPreservingStarred(listOf(finalEntity))
                            recentlyCreatedMessageIds[msg.chatId to msg.id] = System.currentTimeMillis()
                            if (msg.chatId == savedMessagesChatId && savedMessagesChatId != 0L && finalEntity.splitGroupId == null && !finalEntity.isFolder) {
                                var mappingChanged = false
                                synchronized(manifestLock) {
                                    if (currentManifest.fileMappings[msg.id.toString()] != resolvedVfId || currentManifest.fileMappings.containsKey(oldId.toString())) {
                                        val updatedMappings = currentManifest.fileMappings.toMutableMap()
                                        updatedMappings.remove(oldId.toString())
                                        updatedMappings[msg.id.toString()] = resolvedVfId
                                        currentManifest = currentManifest.copy(fileMappings = updatedMappings)
                                        mappingChanged = true
                                    }
                                }
                                if (mappingChanged) scheduleSaveLocalManifest()
                                sendFileMetadata(msg.id, finalEntity.name, resolvedVfId, finalEntity.isEncrypted, finalEntity.createdAt)
                            }
                        }

                        completedMessageSends[key] = msg
                        pendingMessageSends.remove(key)?.complete(msg)
                        val queuedMeta = sendResultQueuedMeta.remove(key)
                        val lagMs = queuedMeta?.first?.let { System.currentTimeMillis() - it } ?: 0L
                        val wasLate = queuedMeta?.second == false
                        if (lagMs >= 500L || wasLate) {
                            UploadLifecycleLogger.sendResultLag("msg_${msg.id}", lagMs, late = wasLate)
                        }
                        if (persistedEntity != null) {
                            val tdFile = tdFileOf(msg)
                            val candidate = HomeUploadReconcile.Candidate(
                                messageId = msg.id,
                                chatId = msg.chatId,
                                isConfirmed = true,
                                dateSec = msg.date.toLong(),
                                caption = messageCaptionText(msg),
                                fileName = persistedEntity.name,
                                virtualFolderId = persistedEntity.virtualParentId,
                                byteSize = tdFile?.let { HomeUploadReconcile.effectiveTelegramFileSize(it.size, it.expectedSize) }
                                    ?.takeIf { it > 0L } ?: persistedEntity.size,
                                remoteUniqueId = tdFile?.remote?.uniqueId?.takeIf { it.isNotBlank() }
                                    ?: persistedEntity.remoteUniqueId?.takeIf { it.isNotBlank() },
                                isEncrypted = persistedEntity.isEncrypted
                            )
                            homeIncomingUploadStore.resolveLateConfirmation(eventSlot, candidate, savedMessagesChatId)?.let { resolved ->
                                resolved.jobKey?.let { jk ->
                                    runCatching { uploadJobStore.delete(jk) }
                                    runningUploadJobs.remove(jk)
                                }
                                UploadLifecycleLogger.reconcileHit(
                                    key = resolved.id,
                                    source = "late_update",
                                    matchKind = "late_confirm",
                                    pages = 0,
                                    elapsedMs = lagMs
                                )
                            }
                        }
                    }
                    is TdApi.UpdateMessageSendFailed -> {
                        val key = SendKey(eventSlot, update.message?.chatId ?: continue, update.oldMessageId)
                        val failedState = update.message?.sendingState as? TdApi.MessageSendingStateFailed
                        val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(
                            update.error?.code ?: 0,
                            update.error?.message,
                            failedState?.retryAfter ?: 0.0
                        )
                        val effectiveErr = when {
                            retrySec != null && com.awd.teledrive.core.TdErrors.retryAfterSec(update.error?.code ?: 0, update.error?.message) == null ->
                                TdApi.Error(429, "Too Many Requests: retry after $retrySec")
                            update.error != null -> update.error
                            else -> TdApi.Error(500, "Message send failed")
                        }
                        failedSendErrors[key] = effectiveErr
                        failedMessageSends[key] = true
                        pendingSendMetaMap.remove(key)
                        pendingMessageSends.remove(key)?.complete(null)
                    }
                    is TdApi.UpdateAuthorizationState -> {
                        if (update.authorizationState is TdApi.AuthorizationStateReady) {
                            fetchFiles(0L)
                            resumeSplitUploads()
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DriveRepo", "Handling a send result failed", e)
            }
        }
    }

    private fun onAccountSlotSwitched() {
        val newActiveSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        // Stop (without deleting journals) any running Move/Copy runners belonging to another slot (B3).
        activeMoveCopySlots.entries
            .filter { it.value != newActiveSlot }
            .map { it.key }
            .forEach { jobId ->
                activeMoveCopyJobs[jobId]?.cancel()
            }
        cloudSaveJob?.cancel()
        cloudSaveJob = null
        manifestRetryJob?.cancel()
        manifestRetryJob = null
        autoBackupJob?.cancel()
        autoBackupJob = null
        virtualFolderSyncJob?.cancel()
        virtualFolderSyncJob = null
        synchronized(this) { synchronized(manifestLock) {
            savedMessagesChatId = 0L
            _savedMessagesChatIdFlow.value = 0L
            currentManifest = TeleDriveManifest(updatedAt = 0L)
            manifestMessageId = 0L
            readPrimaryManifestFileIds = emptySet()
            readPrimaryTextManifestIds = emptySet()
            manifestRetryAttempt = 0
            pausedJobs.value = emptyList()
            skippedSplits.value = emptyList()
            verifiedElapsed = 0L
            lastVerified.value = 0L
            verificationDetail.value = ""
            cachedPrimary = null
            mergedFiles = emptyList()
            folderPrefetchJob?.cancel()
            vfolderPrefetchComplete = false
            pendingDiscoveredManifestFileIds.clear()
            _restoreStatus.value = DriveRestoreStatus.Idle
            driveStructureComplete = false
            savedMessagesHistoryComplete = false
            completedFilePathCache.clear()
            pendingPathUpdates.clear()
            folderColorCache.clear()
            offlineFileExistsCache.clear()
            lastChatFetchTimeMs.clear()
            lastFullSyncTimeMs = 0L
            preloadedChannelIds.clear()
            pendingOfflineDownloads.clear()
            pendingSendMetaMap.clear()
            recentlyCreatedMessageIds.clear()
            liveFileUploadBytes.clear()
            liveFileDownloadBytes.clear()
            completedMessageSends.clear()
            failedMessageSends.clear()
            failedSendErrors.clear()
            userRequestedFileIds.clear()
            folderStatsCachePersistJob?.cancel()
            folderStatsCachePersistJob = null
            latestLiveFolderStats = null
            latestFolderStatsIndex = null
            cachedFolderStatsLookup = null
            loadLocalManifest()
            _folderColorVersion.value = System.currentTimeMillis()
        } }
        scope.launch {
            cleanupRecoveredFoldersInDb()
            syncVirtualFoldersToDb()
            reconcileTrashStatesInDb()
            purgeExpiredTrashItems()
            telegramClient.send(TdApi.GetAuthorizationState()) { state ->
                if (state is TdApi.AuthorizationStateReady) {
                    fetchFiles(0L, forceRefresh = true)
                    resumeSplitUploads()
                }
            }
        }
    }

    private fun loadLocalManifest() {
        cloudManifestLoaded = false
        saveAfterLoadPending = false
        val slot = activeSlot()
        try {
            val prefs = manifestPrefs
            val cachedSavedChatId = prefs.getLong("saved_messages_chat_id", 0L)
            if (cachedSavedChatId != 0L) {
                savedMessagesChatId = cachedSavedChatId
                _savedMessagesChatIdFlow.value = cachedSavedChatId
                // C-03: One-time safe pruning of legacy _0_<msgId> keys once savedMessagesChatId is known.
                if (!prefs.getBoolean("legacy_zero_keys_pruned_v1", false)) {
                    scope.launch(manifestDiskDispatcher) {
                        com.awd.teledrive.data.local.ManifestFileStore.pruneLegacyZeroKeys(prefs, cachedSavedChatId)
                    }
                }
            } else {
                savedMessagesChatId = 0L
                _savedMessagesChatIdFlow.value = 0L
            }
            manifestMessageId = prefs.getLong("manifest_message_id", 0L)
            val loadRes = manifestFileStore.loadOrMigrate(slot, prefs)
            wasFreshInstallSession = loadRes.manifest == null
            if (loadRes.manifest != null) {
                currentManifest = sanitizeManifest(applyLocalRenames(loadRes.manifest))
            } else {
                // Nothing stored on this phone (new install, cleared data): an empty manifest must
                // never count as newer than the one in the cloud.
                currentManifest = TeleDriveManifest(updatedAt = 0L)
            }
        } catch (e: Exception) {
            Log.e("DriveRepo", "Failed to load local manifest: ${e.message}")
            wasFreshInstallSession = true
            currentManifest = TeleDriveManifest(updatedAt = 0L)
        }
    }

    private fun manifestPrefsForSlot(slot: String): android.content.SharedPreferences {
        val clean = slot.ifBlank { "default" }
        val prefName = if (clean == "default") "teledrive_manifest_store" else "teledrive_manifest_store_$clean"
        return context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
    }

    private fun persistManifestScalarPrefs(slot: String, msgIdSnap: Long, savedChatSnap: Long) {
        runCatching {
            val prefs = manifestPrefsForSlot(slot)
            val needMsgId = prefs.getLong("manifest_message_id", -1L) != msgIdSnap
            val needSavedId = savedChatSnap != 0L && prefs.getLong("saved_messages_chat_id", 0L) != savedChatSnap
            if (needMsgId || needSavedId) {
                val editor = prefs.edit()
                if (needMsgId) editor.putLong("manifest_message_id", msgIdSnap)
                if (needSavedId) editor.putLong("saved_messages_chat_id", savedChatSnap)
                editor.apply()
            }
        }
    }

    /**
     * Persists [currentManifest] atomically to [ManifestFileStore] off-lock via a non-cancelling,
     * slot-isolated, latest-wins coalesced writer. Captures `(slot, seq, snapshot)` atomically
     * inside `manifestLock` so account switches or rapid deletes never cross-write or overlap.
     */
    private fun saveLocalManifest() {
        pendingManifestSaveJob?.cancel()
        pendingManifestSaveJob = null
        val (slot, seq, manifestSnap, msgIdSnap, savedChatSnap) = synchronized(manifestLock) {
            val s = activeSlot()
            val q = manifestSaveSeq.incrementAndGet()
            SaveSnapshot(s, q, currentManifest, manifestMessageId, savedMessagesChatId)
        }
        persistManifestScalarPrefs(slot, msgIdSnap, savedChatSnap)
        localManifestCoalescer.enqueue(slot, seq, manifestSnap)
    }

    private data class SaveSnapshot(
        val slot: String,
        val seq: Long,
        val manifest: TeleDriveManifest,
        val msgId: Long,
        val savedChatId: Long
    )

    /** Coalesces frequent per-file manifest saves during bulk uploads/moves into a single atomic file write every 1.5s. */
    private fun scheduleSaveLocalManifest() {
        val existing = pendingManifestSaveJob
        if (existing != null && existing.isActive) return
        pendingManifestSaveJob = scope.launch {
            kotlinx.coroutines.delay(1_500L)
            pendingManifestSaveJob = null
            saveLocalManifest()
        }
    }

    private fun saveLocalRename(virtualId: String, newName: String, timestampSec: Long) {
        manifestPrefs.edit()
            .putString("rename_$virtualId", "$timestampSec|$newName")
            .apply()
    }

    private fun saveLocalFileRename(messageId: Long, chatId: Long, newName: String) {
        if (newName.isBlank()) return
        val resolvedChat = if (chatId == 0L) savedMessagesChatId else chatId
        manifestPrefs.edit()
            .putString("file_rename_${resolvedChat}_$messageId", newName)
            .apply()
    }

    // Message ids repeat across chats (every channel starts at 1), so only the chat-qualified key is
    // read; the message-id-only key that older versions also wrote could belong to another chat.
    private fun getLocalFileRename(messageId: Long, chatId: Long): String? {
        if (chatId == 0L) return manifestPrefs.getString("file_rename_0_$messageId", null)?.takeIf { it.isNotBlank() }
        return manifestPrefs.getString("file_rename_${chatId}_$messageId", null)?.takeIf { it.isNotBlank() }
    }

    private fun saveLocalFileVirtualParent(messageId: Long, chatId: Long, virtualFolderId: String) {
        val cleanVf = virtualFolderId.ifBlank { "0" }
        val resolvedChat = if (chatId == 0L) savedMessagesChatId else chatId
        manifestPrefs.edit()
            .putString("file_vf_${resolvedChat}_$messageId", cleanVf)
            .apply()
    }

    private fun getLocalFileVirtualParent(messageId: Long, chatId: Long): String? {
        if (chatId == 0L) return null
        return manifestPrefs.getString("file_vf_${chatId}_$messageId", null)?.takeIf { it.isNotBlank() }
    }

    private fun saveLocalFileOriginalTime(messageId: Long, chatId: Long, timestampMs: Long) {
        if (timestampMs <= 0L) return
        val resolvedChat = if (chatId == 0L) savedMessagesChatId else chatId
        manifestPrefs.edit()
            .putLong("file_otime_${resolvedChat}_$messageId", timestampMs)
            .apply()
    }

    /** Writes rename, virtual parent, and original timestamp keys in a single SharedPreferences edit (C-03: no legacy _0_ duplicates when chatId is known). */
    private fun saveLocalFileMetadataBatch(
        messageId: Long,
        chatId: Long,
        fileName: String,
        virtualFolderId: String,
        timestampMs: Long
    ) {
        val resolvedChat = if (chatId == 0L) savedMessagesChatId else chatId
        val editor = manifestPrefs.edit()
        if (fileName.isNotBlank()) {
            editor.putString("file_rename_${resolvedChat}_$messageId", fileName)
        }
        val cleanVf = virtualFolderId.ifBlank { "0" }
        editor.putString("file_vf_${resolvedChat}_$messageId", cleanVf)
        if (timestampMs > 0L) {
            editor.putLong("file_otime_${resolvedChat}_$messageId", timestampMs)
        }
        editor.apply()
    }

    private fun getLocalFileOriginalTime(messageId: Long, chatId: Long): Long? {
        val t1 = manifestPrefs.getLong("file_otime_${chatId}_$messageId", 0L)
        return if (t1 > 0L) t1 else null
    }

    private fun resolveOriginalTimestamp(messageId: Long, chatId: Long, caption: String, fallbackMsgDateSec: Int): Long {
        pendingSendMetaMap[SendKey(activeSlot(), chatId, messageId)]?.originalTimestamp?.takeIf { it > 0L }?.let { return it }
        getLocalFileOriginalTime(messageId, chatId)?.let { return it }
        parseOriginalTimestampTag(caption)?.takeIf { it > 0L }?.let { ts ->
            saveLocalFileOriginalTime(messageId, chatId, ts)
            return ts
        }
        return fallbackMsgDateSec.toLong() * 1000L
    }

    private fun resolveFileName(
        messageId: Long,
        chatId: Long,
        caption: String,
        rawTelegramFileName: String,
        splitOriginalName: String?,
        fallbackName: String
    ): String {
        getLocalFileRename(messageId, chatId)?.let { return it }
        val normalizedChat = if (chatId == 0L) savedMessagesChatId else chatId
        currentManifest.fileRenames["${normalizedChat}_$messageId"]?.takeIf { it.isNotBlank() }?.let { return it }
        if (normalizedChat == savedMessagesChatId) {
            currentManifest.fileRenames["0_$messageId"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (!splitOriginalName.isNullOrBlank()) {
            return cleanEncryptedFileName(splitOriginalName)
        }
        val captionCleanName = SplitCaption.stripMetadataTags(caption)
        if (captionCleanName.isNotBlank() && !captionCleanName.startsWith("[TD_SPLIT")) {
            return cleanEncryptedFileName(captionCleanName)
        }
        if (rawTelegramFileName.isNotBlank()) {
            return cleanEncryptedFileName(rawTelegramFileName)
        }
        return fallbackName
    }

    private fun applyLocalRenames(manifest: TeleDriveManifest): TeleDriveManifest {
        val allEntries = manifestPrefs.all
        val updatedFolders = manifest.virtualFolders.toMutableMap()
        val updatedChannelColors = manifest.channelFolderColors.toMutableMap()
        var foldersChanged = false
        var channelColorsChanged = false
        allEntries.forEach { (key, value) ->
            if (key.startsWith("rename_") && value is String) {
                val virtualId = key.removePrefix("rename_")
                val sepIdx = value.indexOf('|')
                if (sepIdx != -1) {
                    val renamedAt = value.substring(0, sepIdx).toLongOrNull() ?: 0L
                    val newName = value.substring(sepIdx + 1)
                    val existing = updatedFolders[virtualId]
                    if (existing != null && newName.isNotBlank()) {
                        val existingTime = maxOf(existing.updatedAt, existing.createdAt)
                        if (renamedAt >= existingTime && (existing.name != newName || existing.updatedAt < renamedAt)) {
                            updatedFolders[virtualId] = existing.copy(name = newName, updatedAt = renamedAt)
                            foldersChanged = true
                        }
                    }
                }
            } else if (key.startsWith("folder_color_") && value is String) {
                val folderKey = key.removePrefix("folder_color_")
                val existing = updatedFolders[folderKey]
                if (existing != null && existing.colorHex != value.ifBlank { null }) {
                    updatedFolders[folderKey] = existing.copy(colorHex = value.ifBlank { null })
                    foldersChanged = true
                } else if (!folderKey.startsWith("vf_") && folderKey.toLongOrNull() != null) {
                    val clean = value.trim()
                    if (clean.isNotEmpty() && updatedChannelColors[folderKey] == null) {
                        updatedChannelColors[folderKey] = clean
                        channelColorsChanged = true
                    }
                }
            }
        }
        return if (foldersChanged || channelColorsChanged) {
            manifest.copy(
                virtualFolders = if (foldersChanged) updatedFolders else manifest.virtualFolders,
                channelFolderColors = if (channelColorsChanged) updatedChannelColors else manifest.channelFolderColors
            )
        } else {
            manifest
        }
    }

    private fun getResolvedFolderColor(isVirtual: Boolean, virtualId: String?, telegramChatId: Long): String? {
        val key = if (isVirtual) (virtualId ?: telegramChatId.toString()) else telegramChatId.toString()
        folderColorCache[key]?.let { cached ->
            return cached.takeIf { it.isNotEmpty() }
        }
        val localPref = manifestPrefs.getString("folder_color_$key", null)
        val resolved = if (localPref != null) {
            localPref.takeIf { it.isNotBlank() }
        } else if (isVirtual && virtualId != null) {
            currentManifest.virtualFolders[virtualId]?.colorHex?.takeIf { it.isNotBlank() }
        } else {
            currentManifest.channelFolderColors[key]?.takeIf { it.isNotBlank() }
        }
        folderColorCache[key] = resolved ?: ""
        return resolved
    }

    fun setFolderColor(folder: DriveItem.Folder, colorHex: String?) {
        val cleanColor = colorHex?.trim()?.takeIf { it.isNotEmpty() }
        val key = if (folder.isVirtual) (folder.virtualId ?: folder.id.toString()) else folder.telegramChatId.toString()
        folderColorCache[key] = cleanColor ?: ""
        manifestPrefs.edit()
            .putString("folder_color_$key", cleanColor ?: "")
            .apply()

        val nowSec = System.currentTimeMillis() / 1000
        if (folder.isVirtual && folder.virtualId != null) {
            val vid = folder.virtualId
            var updatedFolder: VirtualFolder? = null
            var metaMsgId: Long? = null
            synchronized(manifestLock) {
                val existing = currentManifest.virtualFolders[vid]
                if (existing != null) {
                    val uf = existing.copy(colorHex = cleanColor, updatedAt = nowSec)
                    updatedFolder = uf
                    val updatedMap = currentManifest.virtualFolders.toMutableMap()
                    updatedMap[vid] = uf
                    currentManifest = currentManifest.copy(virtualFolders = updatedMap, updatedAt = nowSec)
                    metaMsgId = currentManifest.folderMetadataIds[vid]
                    saveLocalManifest()
                }
            }
            saveCloudManifest()
            if (updatedFolder != null && savedMessagesChatId != 0L) {
                val metaJson = json.encodeToString(updatedFolder)
                val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
                val formatted = TdApi.FormattedText(text, emptyArray())
                if (metaMsgId != null && metaMsgId != 0L) {
                    telegramClient.send(
                        TdApi.EditMessageText(
                            savedMessagesChatId,
                            metaMsgId!!,
                            null,
                            TdApi.InputMessageText(formatted, null, true)
                        )
                    ) {}
                }
            }
        } else {
            synchronized(manifestLock) {
                val updatedColors = currentManifest.channelFolderColors.toMutableMap()
                if (cleanColor != null) updatedColors[key] = cleanColor else updatedColors.remove(key)
                currentManifest = currentManifest.copy(
                    channelFolderColors = updatedColors,
                    updatedAt = maxOf(currentManifest.updatedAt, nowSec)
                )
                saveLocalManifest()
            }
            saveCloudManifest()
        }
        _folderColorVersion.value = System.currentTimeMillis()
    }

    private suspend fun cleanupRecoveredFoldersInDb() {
        try {
            val recoveredIds = driveDao.cleanupRecoveredFoldersAndRescueChildren()
            if (recoveredIds.isNotEmpty()) {
                synchronized(manifestLock) {
                    val nowSec = System.currentTimeMillis() / 1000
                    val updatedDeleted = currentManifest.deletedFolderIds.toMutableMap()
                    val metadataToDelete = mutableListOf<Long>()
                    recoveredIds.forEach { id ->
                        updatedDeleted[id] = nowSec
                        currentManifest.folderMetadataIds[id]?.let { msgId ->
                            if (msgId != 0L) metadataToDelete.add(msgId)
                        }
                    }
                    currentManifest = sanitizeManifest(currentManifest.copy(deletedFolderIds = updatedDeleted))
                    saveLocalManifest()
                    if (metadataToDelete.isNotEmpty() && savedMessagesChatId != 0L) {
                        val chatId = savedMessagesChatId
                        metadataToDelete.distinct().chunked(100).forEach { chunk ->
                            telegramClient.send(TdApi.DeleteMessages(chatId, chunk.toLongArray(), true)) {}
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("DriveRepo", "Error cleaning up recovered folders: ${e.message}")
        }
    }

    fun retryManifestSync() {
        manifestRetryJob?.cancel()
        if (savedMessagesChatId == 0L) fetchFiles(0L, forceRefresh = true)
        else fetchCloudManifest(force = true) { syncFolders { loadAllDriveItems(savedMessagesChatId) } }
    }

    private fun scheduleManifestRetry(slot: String, chatId: Long, onComplete: () -> Unit) {
        if (activeSlot() != slot || savedMessagesChatId != chatId) return
        val attempt = ++manifestRetryAttempt
        val delaySec = VerificationPolicy.retrySeconds(attempt)
        _restoreStatus.value = DriveRestoreStatus.Retrying(attempt, delaySec)
        manifestRetryJob?.cancel()
        manifestRetryJob = scope.launch {
            val wake = retryWake.value
            withTimeoutOrNull(delaySec * 1000L) { retryWake.first { it != wake } }
            combine(foreground, moveCopyConnectionFlow, VerificationPolicy::canRetry).first { it }
            if (activeSlot() == slot && savedMessagesChatId == chatId && !cloudManifestLoaded) {
                if (chatId == 0L) fetchFiles(forceRefresh = true)
                else fetchCloudManifest(onComplete = onComplete)
            }
        }
    }

    private suspend fun searchManifestMessagesPaged(
        slot: String,
        chatId: Long,
        query: String,
        filter: TdApi.SearchMessagesFilter?,
        maxPages: Int
    ): Pair<List<TdApi.Message>, Boolean> {
        val collected = ArrayList<TdApi.Message>()
        var fromId = 0L
        var exhausted = false
        for (page in 0 until maxPages) {
            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) {
                return collected to false
            }
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = query
            req.fromMessageId = fromId
            req.limit = 100
            if (filter != null) req.filter = filter
            val res = withTimeoutOrNull(20_000L) { sendForAccount(slot, req) }
            val parsed = searchResultMessages(res)
            if (parsed == null) {
                if (query == MANIFEST_PREFIX && slot == activeSlot()) {
                    verificationDetail.value = if (res == null) "Search timeout · page ${page + 1}"
                        else "Search error ${(res as? TdApi.Error)?.code} · page ${page + 1}"
                }
                return collected to false
            }
            val (msgs, next) = parsed
            if (query == MANIFEST_PREFIX) msgs.filterTo(collected) { !isBackupManifestMessage(it) }
            else collected.addAll(msgs)
            if (next == fromId && next != 0L && res is TdApi.FoundChatMessages) return collected to false
            if (next == 0L || next == fromId) {
                exhausted = true
                break
            }
            fromId = next
        }
        return collected to exhausted
    }

    private fun isPrimaryTextManifestMessage(msg: TdApi.Message): Boolean {
        val content = msg.content as? TdApi.MessageText ?: return false
        val text = content.text.text
        return !text.contains(MANIFEST_BACKUP_PREFIX) && (
            text.contains(MANIFEST_PREFIX) ||
                (!text.startsWith(VFOLDER_META_PREFIX) && !text.startsWith(FILE_META_PREFIX) && text.contains("\"virtualFolders\""))
            )
    }

    private fun isBackupManifestMessage(msg: TdApi.Message): Boolean = when (val content = msg.content) {
        is TdApi.MessageText -> content.text.text.startsWith(MANIFEST_BACKUP_PREFIX)
        is TdApi.MessageDocument -> content.caption?.text?.startsWith(MANIFEST_BACKUP_PREFIX) == true
        else -> false
    }

    /**
     * Fetches, downloads, verifies, and merges all cloud manifests for the active account.
     *
     * Safety invariants:
     * - Only trust complete discovery with decoded inputs. An unreadable older file needs
     *   a matching receipt from a previously confirmed canonical merge. Never waive the newest.
     * - Never deletes any manifest message during read/recovery.
     * - On fresh install, also discovers & merges `#TELEDRIVE_MANIFEST_BACKUP_*` read-only if the
     *   primary manifest is missing or has no trash marks.
     * - On any incomplete read or decode failure, keeps [cloudManifestLoaded] = false, blocks
     *   destructive ops & cloud writes, and schedules automatic backoff retry.
     */
    fun fetchCloudManifest(force: Boolean = false, onComplete: () -> Unit = {}) {
        val chatId = savedMessagesChatId
        if (chatId == 0L) return onComplete()
        val slot = activeSlot()
        val requestedCycle = verificationCycle
        scope.launch {
            cloudManifestFetchMutex.withLock {
                if (activeSlot() != slot || savedMessagesChatId != chatId) return@withLock
                if (requestedCycle != verificationCycle || (!force && VerificationPolicy.fresh(
                        cloudManifestLoaded, verifiedElapsed, android.os.SystemClock.elapsedRealtime()))) {
                    if (cloudManifestLoaded || !wasFreshInstallSession) onComplete()
                    return@withLock
                }
                manifestRetryJob?.cancel()
                manifestRetryJob = null
                cloudManifestLoaded = false
                _restoreStatus.value = DriveRestoreStatus.Syncing
                verificationDetail.value = ""
                val ok = try {
                    discoverManifest(slot, chatId, force)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    verificationDetail.value = "Verification error · ${e.javaClass.simpleName}"
                    Log.e("DriveRepo", "Manifest verification failed", e)
                    false
                }
                if (activeSlot() != slot || savedMessagesChatId != chatId) return@withLock
                verificationCycle++
                if (!ok) {
                    cloudManifestLoaded = false
                    CrashLog.record("verify failed ${verificationDetail.value}")
                    scheduleManifestRetry(slot, chatId, onComplete)
                    if (!wasFreshInstallSession) onComplete()
                    return@withLock
                }
                val cycle = verificationCycle
                verifiedElapsed = android.os.SystemClock.elapsedRealtime()
                lastVerified.value = System.currentTimeMillis()
                scope.launch {
                    kotlinx.coroutines.delay(8_000)
                    if (cycle == verificationCycle && activeSlot() == slot && _restoreStatus.value is DriveRestoreStatus.Verified)
                        _restoreStatus.value = DriveRestoreStatus.Idle
                }
                if (saveAfterLoadPending) {
                    saveAfterLoadPending = false
                    saveCloudManifest(localAlreadySaved = true)
                }
                onComplete()
                if (folderPrefetchJob?.isActive != true) {
                    folderPrefetchJob = scope.launch {
                        if (slot == activeSlot() && cloudManifestLoaded) prefetchVirtualFolderMetadataBatched(slot, chatId)
                    }
                }
                migrateLocalStarsOnce()
                purgeExpiredTrashItems()
                maybeScheduleAutoBackup(slot, chatId)
            }
        }
    }

    private suspend fun discoverManifest(slot: String, chatId: Long, force: Boolean): Boolean {
        withTimeoutOrNull(10_000L) { sendForAccount(slot, TdApi.CreatePrivateChat(chatId, true)) }
        val found = LinkedHashMap<Long, TdApi.Message>()
        val (text, documents, historyObj) = coroutineScope {
            val a = async { searchManifestMessagesPaged(slot, chatId, MANIFEST_PREFIX, null, 10) }
            val b = async { searchManifestMessagesPaged(slot, chatId, MANIFEST_PREFIX, TdApi.SearchMessagesFilterDocument(), 10) }
            val recent = withTimeoutOrNull(20_000L) { sendForAccount(slot, TdApi.GetChatHistory(chatId, 0, 0, 100, false)) }
            Triple(a.await(), b.await(), recent)
        }
        val (textSearchMsgs, textSearchExhausted) = text
        val (docSearchMsgs, docSearchExhausted) = documents
        textSearchMsgs.forEach { found[it.id] = it }
        docSearchMsgs.forEach { found[it.id] = it }
        val recentComplete = historyObj is TdApi.Messages
        (historyObj as? TdApi.Messages)?.messages?.forEach { found[it.id] = it }

        // 3. Fallback bounded history walk when search+recent found 0 primary manifests (e.g. brand-new
        // TDLib session where server search index missed older manifest files beyond message #100).
        val hasPrimarySoFar = found.values.any { isManifestFileMessage(it) || isPrimaryTextManifestMessage(it) }
        var fallbackScanComplete = true
        if (!hasPrimarySoFar && recentComplete) {
            var cursor = (historyObj as? TdApi.Messages)?.messages?.lastOrNull()?.id ?: 0L
            var reachedHistoryEnd = cursor == 0L
            var pages = 0
            while (cursor != 0L && pages < 20) {
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) {
                    fallbackScanComplete = false
                    break
                }
                val pageObj = withTimeoutOrNull(20_000L) {
                    sendForAccount(slot, TdApi.GetChatHistory(chatId, cursor, 0, 100, false))
                } as? TdApi.Messages
                if (pageObj == null) {
                    fallbackScanComplete = false
                    break
                }
                val batch = pageObj.messages.filter { it.id != cursor }
                if (batch.isEmpty()) {
                    reachedHistoryEnd = true
                    break
                }
                batch.forEach { msg ->
                    if (isManifestFileMessage(msg) || isPrimaryTextManifestMessage(msg) || isBackupManifestMessage(msg)) {
                        found[msg.id] = msg
                    }
                }
                if (found.values.any { isManifestFileMessage(it) || isPrimaryTextManifestMessage(it) }) {
                    break
                }
                cursor = batch.last().id
                pages++
            }
            // If we scanned 20 pages without hitting end AND without finding any manifest, absence is
            // only proven if both server searches also completed cleanly.
            if (!reachedHistoryEnd && !textSearchExhausted && !docSearchExhausted) {
                fallbackScanComplete = false
            }
        }

        val discoveryComplete = textSearchExhausted && docSearchExhausted && recentComplete && fallbackScanComplete
        val hasConfirmedPrimary = found.values.any {
            it.sendingState == null && (isManifestFileMessage(it) || isPrimaryTextManifestMessage(it))
        }

        // C-02: Network/history failure or zero primaries on incomplete discovery stays unverified.
        // If recent history succeeded and we already found at least one confirmed primary manifest,
        // proceed to decode newest-first so a 10-page search cap never deadlocks verification.
        if (!recentComplete || (!discoveryComplete && !hasConfirmedPrimary)) {
            if (verificationDetail.value.isEmpty()) verificationDetail.value =
                if (!recentComplete) "History timeout or error" else "Incomplete discovery · ${found.size} messages"
            return false
        }
        return processManifestMessages(slot, chatId, found.values.toList(), discoveryComplete, force)
    }

    private suspend fun prefetchVirtualFolderMetadataBatched(slot: String, chatId: Long) {
        try {
            val discoveredFolders = ArrayList<Pair<Long, VirtualFolder>>()
            val recoveredMsgIds = ArrayList<Long>()
            val recoveredFolderIds = HashSet<String>()
            var folderFrom = 0L
            for (page in 0 until 20) {
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return
                val req = TdApi.SearchChatMessages()
                req.chatId = chatId
                req.query = VFOLDER_META_PREFIX
                req.fromMessageId = folderFrom
                req.limit = 100
                val res = withTimeoutOrNull(20_000L) { sendForAccount(slot, req) }
                val (msgs, next) = searchResultMessages(res) ?: break
                msgs.forEach { msg ->
                    if (msg.chatId != chatId) return@forEach
                    val text = (msg.content as? TdApi.MessageText)?.text?.text ?: return@forEach
                    if (!text.startsWith(VFOLDER_META_PREFIX)) return@forEach
                    val jsonStart = text.indexOf('{')
                    if (jsonStart == -1) return@forEach
                    runCatching { json.decodeFromString<VirtualFolder>(text.substring(jsonStart)) }.getOrNull()?.let { vf ->
                        if (vf.name.startsWith("Recovered_")) {
                            recoveredMsgIds.add(msg.id)
                            recoveredFolderIds.add(vf.id)
                        } else {
                            discoveredFolders.add(msg.id to vf)
                        }
                    }
                }
                if (msgs.isEmpty() || next == 0L || next == folderFrom) break
                folderFrom = next
            }

            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return

            var manifestChanged = false
            synchronized(manifestLock) {
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return
                val nowSec = System.currentTimeMillis() / 1000
                val updatedDeleted = currentManifest.deletedFolderIds.toMutableMap()
                val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()

                recoveredFolderIds.forEach { id ->
                    updatedDeleted[id] = maxOf(updatedDeleted[id] ?: 0L, nowSec)
                    manifestChanged = true
                }

                discoveredFolders.forEach { (msgId, vf) ->
                    val deletedAt = updatedDeleted[vf.id]
                    if (deletedAt != null && vf.createdAt <= deletedAt) return@forEach
                    val existing = updatedFolders[vf.id]
                    val vfEffectiveTime = maxOf(vf.updatedAt, vf.createdAt)
                    val existingEffectiveTime = if (existing != null) maxOf(existing.updatedAt, existing.createdAt) else -1L
                    if (existing == null || vfEffectiveTime > existingEffectiveTime) {
                        updatedFolders[vf.id] = vf
                        manifestChanged = true
                    }
                    if (updatedMetaIds[vf.id] != msgId) {
                        updatedMetaIds[vf.id] = msgId
                        manifestChanged = true
                    }
                }

                if (manifestChanged) {
                    currentManifest = ManifestStateLogic.withChecksum(
                        sanitizeManifest(
                            applyLocalRenames(
                                currentManifest.copy(
                                    virtualFolders = updatedFolders,
                                    folderMetadataIds = updatedMetaIds,
                                    deletedFolderIds = updatedDeleted
                                )
                            )
                        )
                    )
                    saveLocalManifest()
                }
            }

            if (recoveredMsgIds.isNotEmpty() && chatId != 0L) {
                recoveredMsgIds.distinct().chunked(100).forEach { chunk ->
                    telegramClient.sendToSlot(slot, TdApi.DeleteMessages(chatId, chunk.toLongArray(), true)) {}
                }
            }
            vfolderPrefetchComplete = true
            cleanupRecoveredFoldersInDb()
            syncVirtualFoldersToDb(immediate = true)
            reconcileTrashStatesInDb()
        } catch (e: Exception) {
            Log.w("DriveRepo", "Batched folder data prefetch failed: ${e.message}")
        }
    }

    /** Messages of a SearchChatMessages answer (newer TDLib answers FoundChatMessages) and the next page id. */
    private fun searchResultMessages(res: TdApi.Object?): Pair<Array<TdApi.Message>, Long>? = when (res) {
        is TdApi.FoundChatMessages -> res.messages to res.nextFromMessageId
        is TdApi.Messages -> res.messages to (res.messages.lastOrNull()?.id ?: 0L)
        else -> null
    }

    private fun isManifestFileMessage(msg: TdApi.Message): Boolean {
        val doc = msg.content as? TdApi.MessageDocument ?: return false
        val caption = doc.caption?.text ?: return false
        return caption.startsWith(MANIFEST_PREFIX) && !caption.startsWith(MANIFEST_BACKUP_PREFIX) &&
            doc.document.fileName.startsWith(MANIFEST_FILE_PREFIX)
    }

    /** Downloads a manifest file and returns its JSON text (null when it cannot be read now). */
    private suspend fun readManifestFile(
        msg: TdApi.Message,
        slot: String = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
    ): String? {
        val doc = msg.content as? TdApi.MessageDocument ?: return null
        val file = withTimeoutOrNull(60_000L) { sendForAccount(slot, TdApi.DownloadFile(doc.document.document.id, 32, 0, 0, true)) } as? TdApi.File
        val path = file?.local?.path?.takeIf { file.local.isDownloadingCompleted && it.isNotEmpty() } ?: return null
        return runCatching { File(path).readText() }.getOrNull()
    }

    private fun decodeManifestJson(rawText: String): TeleDriveManifest? {
        val jsonStartIndex = rawText.indexOf('{')
        if (jsonStartIndex == -1) return null
        return runCatching {
            json.decodeFromString<TeleDriveManifest>(rawText.substring(jsonStartIndex).trim())
        }.onFailure {
            Log.e("DriveRepo", "Error decoding manifest JSON: ${it.message}")
        }.getOrNull()
    }

    /**
     * Read-only discovery of `#TELEDRIVE_MANIFEST_BACKUP_*` messages in Saved Messages for
     * first-run recovery when primary manifests are missing or lost trash marks. Never deletes anything.
     */
    private suspend fun discoverAndDecodeBackupManifests(
        slot: String,
        chatId: Long,
        alreadySeenMessages: List<TdApi.Message>
    ): List<TeleDriveManifest> {
        val backupMsgs = LinkedHashMap<Long, TdApi.Message>()
        alreadySeenMessages.filter { isBackupManifestMessage(it) }.forEach { backupMsgs[it.id] = it }

        val (textBackups, _) = searchManifestMessagesPaged(slot, chatId, MANIFEST_BACKUP_PREFIX, null, 5)
        textBackups.filter { isBackupManifestMessage(it) }.forEach { backupMsgs[it.id] = it }

        val (docBackups, _) = searchManifestMessagesPaged(
            slot,
            chatId,
            MANIFEST_BACKUP_PREFIX,
            TdApi.SearchMessagesFilterDocument(),
            5
        )
        docBackups.filter { isBackupManifestMessage(it) }.forEach { backupMsgs[it.id] = it }

        if (backupMsgs.isEmpty()) return emptyList()
        if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return emptyList()

        val gate = kotlinx.coroutines.sync.Semaphore(3)
        return coroutineScope {
            backupMsgs.values.sortedBy { it.id }.map { msg ->
                async {
                    gate.withPermit {
                        if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return@withPermit null
                        val raw = when (val c = msg.content) {
                            is TdApi.MessageText -> c.text.text
                            is TdApi.MessageDocument -> readManifestFile(msg, slot)
                            else -> null
                        } ?: return@withPermit null
                        decodeManifestJson(raw)
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    /**
     * Downloads, decodes, and merges all discovered primary manifests (and read-only recovery backups
     * when needed). Returns true ONLY when state is complete & verified so [cloudManifestLoaded] may
     * safely become true. Never deletes any manifest message here.
     */
    private suspend fun processManifestMessages(
        slot: String,
        slotChatId: Long,
        messages: List<TdApi.Message>,
        discoveryComplete: Boolean,
        force: Boolean
    ): Boolean {
        // C-02: Ignore in-flight/unconfirmed sends (`sendingState != null`) instead of letting a
        // stuck send deadlock verification forever.
        val confirmedFiles = messages.filter { isManifestFileMessage(it) && it.sendingState == null }.sortedBy { it.id }
        val confirmedTexts = messages.filter { isPrimaryTextManifestMessage(it) && it.sendingState == null }.sortedBy { it.date }
        val skippedPendingCount = messages.count {
            (isManifestFileMessage(it) || isPrimaryTextManifestMessage(it)) && it.sendingState != null
        }

        // 1. Download and decode primary manifest files newest-first (bounded concurrency).
        val decodedFiles = ArrayList<Pair<Long, TeleDriveManifest>>()
        val identities = confirmedFiles.map { msg ->
            PrimaryFile(msg.id, msg.date, (msg.content as TdApi.MessageDocument).document.document.remote?.uniqueId.orEmpty())
        }
        val newest = identities.lastOrNull()
        val cache = cachedPrimary
        // C-03: Short-circuit BEFORE downloading or decoding when the single canonical manifest file
        // on Telegram is identical to our already-verified cached manifest.
        if (!force &&
            cloudManifestLoaded &&
            !wasFreshInstallSession &&
            discoveryComplete &&
            confirmedFiles.size == 1 &&
            confirmedTexts.isEmpty() &&
            skippedPendingCount == 0 &&
            newest != null &&
            cache != null &&
            cache.first == newest &&
            newest.remoteId.isNotBlank() &&
            cache.second.stateChecksum.isNotBlank() &&
            ManifestStateLogic.verifyChecksum(cache.second)
        ) {
            manifestRetryAttempt = 0
            return true
        }

        val allFileOutcomes = ArrayList<Pair<Long, ManifestVerificationEvaluator.CandidateOutcome>>(identities.size + skippedPendingCount)
        messages.forEach { msg ->
            if ((isManifestFileMessage(msg) || isPrimaryTextManifestMessage(msg)) && msg.sendingState != null) {
                allFileOutcomes.add(msg.id to ManifestVerificationEvaluator.CandidateOutcome.PENDING_SENDING)
            }
        }
        val corruptOrphanIds = LinkedHashSet<Long>()

        for (window in confirmedFiles.zip(identities).asReversed().chunked(3)) {
            val results = coroutineScope {
                window.map { (msg, identity) ->
                    async {
                        val cached = cache?.takeIf {
                            !force && it.first == identity && identity.remoteId.isNotBlank() &&
                                it.second.stateChecksum.isNotBlank() && ManifestStateLogic.verifyChecksum(it.second)
                        }
                        if (cached != null) return@async Triple(identity, cached.second, "")
                        val raw = readManifestFile(msg, slot)
                        val decoded = raw?.let { decodeManifestJson(it) }
                        Triple(identity, decoded, if (raw == null) "download timeout/error" else "decode")
                    }
                }.awaitAll()
            }
            if (activeSlot() != slot) return false
            for ((identity, decoded, error) in results) {
                when {
                    decoded != null -> {
                        decodedFiles.add(identity.id to decoded)
                        allFileOutcomes.add(identity.id to ManifestVerificationEvaluator.CandidateOutcome.VALID)
                    }
                    error == "decode" -> {
                        allFileOutcomes.add(identity.id to ManifestVerificationEvaluator.CandidateOutcome.CORRUPT_UNREADABLE)
                    }
                    else -> {
                        allFileOutcomes.add(identity.id to ManifestVerificationEvaluator.CandidateOutcome.NETWORK_DOWNLOAD_FAILED)
                    }
                }
            }
        }
        decodedFiles.sortBy { it.first }

        // 2. Decode confirmed text manifests (skipping corrupt older orphans if a newer valid manifest exists).
        val decodedTexts = ArrayList<Pair<Long, TeleDriveManifest>>()
        val textOutcomes = ArrayList<Pair<Long, ManifestVerificationEvaluator.CandidateOutcome>>(confirmedTexts.size)
        for (msg in confirmedTexts) {
            val content = msg.content as? TdApi.MessageText ?: continue
            val parsed = decodeManifestJson(content.text.text)
            if (parsed != null) {
                decodedTexts.add(msg.id to parsed)
                textOutcomes.add(msg.id to ManifestVerificationEvaluator.CandidateOutcome.VALID)
            } else if (content.text.text.contains(MANIFEST_PREFIX)) {
                textOutcomes.add(msg.id to ManifestVerificationEvaluator.CandidateOutcome.CORRUPT_UNREADABLE)
            }
        }

        val allOutcomes = (allFileOutcomes + textOutcomes).sortedByDescending { it.first }
        val eval = ManifestVerificationEvaluator.evaluate(
            discoveryRpcSucceeded = true,
            discoveryComplete = discoveryComplete,
            orderedNewestFirst = allOutcomes
        )
        if (!eval.verified) {
            verificationDetail.value = eval.warningDetail.ifBlank { "Manifest verification failed" }
            Log.w("DriveRepo", "Manifest verification stayed unverified: ${verificationDetail.value}")
            return false
        }
        corruptOrphanIds.addAll(eval.corruptOrphanIds)
        if (eval.warningDetail.isNotBlank()) {
            verificationDetail.value = eval.warningDetail
            Log.w("DriveRepo", "Manifest verified with warning: ${eval.warningDetail}")
        } else if (!discoveryComplete) {
            verificationDetail.value = "Verified newest manifest (older history skipped)"
        }

        val newestDecodedPair = decodedFiles.lastOrNull()
        val newestDecodedIdentity = newestDecodedPair?.let { pair -> identities.firstOrNull { it.id == pair.first } }
        val canonical = newestDecodedPair?.second

        // 4. First-run / missing-trash recovery: read-only scan of #TELEDRIVE_MANIFEST_BACKUP_* messages
        // (never deletes any manifest or backup message).
        val primaryHasTrash = decodedFiles.any { (_, m) ->
            m.trashedFileIds.isNotEmpty() || m.trashedFolderIds.isNotEmpty() ||
                m.items.values.any { ItemMarksLogic.isTrashed(it) }
        } || decodedTexts.any { (_, m) ->
            m.trashedFileIds.isNotEmpty() || m.trashedFolderIds.isNotEmpty() ||
                m.items.values.any { ItemMarksLogic.isTrashed(it) }
        }
        val backupManifests = if (decodedFiles.isEmpty() || (wasFreshInstallSession && !primaryHasTrash)) {
            discoverAndDecodeBackupManifests(slot, slotChatId, messages)
        } else {
            emptyList()
        }

        if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return false

        val hasV2File = decodedFiles.any { it.second.stateVersion >= 2 }
        val discoveredTextId = if (!hasV2File) {
            decodedTexts.maxByOrNull { it.first }?.first ?: 0L
        } else {
            0L
        }

        var hadRecoveredFolders = false
        var secureIdsToLoad: Set<Long> = emptySet()
        var summary: ManifestVerificationSummary? = null
        synchronized(manifestLock) {
            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return false
            if (discoveredTextId != 0L) {
                manifestMessageId = discoveredTextId
            } else if (hasV2File) {
                manifestMessageId = 0L
            }
            val mergeResult = ManifestStateLogic.mergeCloudCandidates(
                local = currentManifest,
                fileManifests = decodedFiles.map { it.second },
                textManifests = decodedTexts.map { it.second },
                backupManifests = backupManifests,
                savedMessagesChatId = slotChatId
            )
            val afterLocalRenames = applyLocalRenames(mergeResult.merged)
            val sanitized = ManifestStateLogic.withChecksum(sanitizeManifest(afterLocalRenames))
            hadRecoveredFolders = sanitized.virtualFolders != mergeResult.merged.virtualFolders ||
                sanitized.deletedFolderIds != mergeResult.merged.deletedFolderIds
            currentManifest = sanitized
            readPrimaryManifestFileIds = decodedFiles.map { it.first }.toSet()
            mergedFiles = identities.filter { it.id in readPrimaryManifestFileIds }
            cachedPrimary = if (newestDecodedIdentity != null && canonical != null) newestDecodedIdentity to canonical else null
            readPrimaryTextManifestIds = decodedTexts.map { it.first }.toSet()
            corruptManifestIdsToPrune = corruptOrphanIds.toSet()
            // ONLY mark cloudManifestLoaded=true here, AFTER full decode & merge succeeded!
            cloudManifestLoaded = true
            manifestRetryAttempt = 0
            saveLocalManifest()
            secureIdsToLoad = sanitized.secureFolderChatIds.toSet()
            summary = ManifestStateLogic.summarize(
                manifest = sanitized,
                checksumVerified = mergeResult.summary.checksumVerified && ManifestStateLogic.verifyChecksum(sanitized),
                recoveredFromBackups = mergeResult.recoveredFromBackups
            )
            folderColorCache.clear()
        }

        summary?.let { s ->
            _restoreStatus.value = DriveRestoreStatus.Verified(
                summary = s,
                restoredOnFreshInstall = wasFreshInstallSession
            )
            _folderColorVersion.value = System.currentTimeMillis()
        }

        // Cleanup of superseded or corrupt orphan manifests happens ONLY in writeCloudManifestNow
        // AFTER a newly merged canonical manifest write is confirmed stored by Telegram.
        val needsCanonicalPersist = (corruptOrphanIds.isNotEmpty() || hadRecoveredFolders || summary?.recoveredFromBackups == true || decodedFiles.size > 1) &&
            accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot
        if (needsCanonicalPersist) {
            saveCloudManifest()
        }
        secureIdsToLoad.forEach { cid -> loadAllDriveItems(cid) }
        return true
    }

    private fun classifyFileContainer(
        parentChatId: Long,
        virtualParentId: String?,
        allFoldersById: Map<Long, DriveItemEntity>,
        allVirtualFoldersById: Map<String, DriveItemEntity>
    ): DriveFileContainerState {
        if (savedMessagesChatId != 0L && parentChatId == 0L) return DriveFileContainerState.EXCLUDED
        var containerTrashed = false
        if (currentManifest.trashedFolderIds.containsKey(parentChatId.toString())) {
            containerTrashed = true
        }
        if (savedMessagesChatId != 0L && parentChatId != 0L && parentChatId != savedMessagesChatId) {
            val parentChannel = allFoldersById[parentChatId]
            if (parentChannel == null) return DriveFileContainerState.EXCLUDED
            if (parentChannel.isTrashed) containerTrashed = true
        } else if (parentChatId != 0L) {
            val parentChannel = allFoldersById[parentChatId]
            if (parentChannel != null && parentChannel.isTrashed) containerTrashed = true
        }
        val vPid = virtualParentId
        if (!vPid.isNullOrEmpty() && vPid != "0" && vPid != parentChatId.toString()) {
            if (isVirtualFolderOrAncestorTrashed(vPid) != null) {
                containerTrashed = true
            }
            var curParent: String = vPid
            var visited: MutableSet<String>? = null
            var depth = 0
            while (curParent.isNotEmpty() && curParent != "0" && depth < 1000) {
                if (depth > 0) {
                    val set = visited ?: HashSet<String>(4).also { set ->
                        set.add(vPid)
                        visited = set
                    }
                    if (!set.add(curParent)) break
                }
                if (curParent.startsWith("vf_")) {
                    if (currentManifest.deletedFolderIds.containsKey(curParent)) {
                        return DriveFileContainerState.EXCLUDED
                    }
                    if (currentManifest.trashedFolderIds.containsKey(curParent)) {
                        containerTrashed = true
                    }
                    val parentDb = allVirtualFoldersById[curParent]
                    if (parentDb != null && parentDb.isTrashed) {
                        containerTrashed = true
                    }
                    val parentManifest = currentManifest.virtualFolders[curParent]
                    if (parentManifest == null && parentDb == null) {
                        return DriveFileContainerState.EXCLUDED
                    }
                    curParent = parentManifest?.parentId ?: parentDb?.virtualParentId ?: "0"
                } else {
                    val chatId = curParent.toLongOrNull()
                    if (chatId != null && chatId != 0L && chatId != savedMessagesChatId) {
                        if (currentManifest.trashedFolderIds.containsKey(chatId.toString())) {
                            containerTrashed = true
                        }
                        val chFolder = allFoldersById[chatId]
                        if (chFolder != null && chFolder.isTrashed) {
                            containerTrashed = true
                        }
                    }
                    break
                }
                depth++
            }
        }
        return if (containerTrashed) DriveFileContainerState.TRASHED_CONTAINER else DriveFileContainerState.ACTIVE
    }

    /** Queues download & merge of a manifest file discovered late during full Saved Messages history scan. */
    private fun mergeDiscoveredManifestFileAsync(msg: TdApi.Message) {
        if (msg.sendingState != null) return
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val chatId = savedMessagesChatId
        if (chatId == 0L || msg.chatId != chatId) return
        scope.launch {
            try {
                val parsed = readManifestFile(msg, slot)?.let(::decodeManifestJson)
                if (parsed == null) {
                    // C-02: Never let a corrupt/unreadable OLDER history manifest un-verify an
                    // already-verified newer canonical manifest!
                    val newestVerifiedId = cachedPrimary?.first?.id ?: readPrimaryManifestFileIds.maxOrNull() ?: 0L
                    if (slot == activeSlot() && chatId == savedMessagesChatId && msg.id !in readPrimaryManifestFileIds) {
                        if (cloudManifestLoaded && newestVerifiedId > 0L && msg.id < newestVerifiedId) {
                            corruptManifestIdsToPrune = corruptManifestIdsToPrune + msg.id
                            Log.w("DriveRepo", "Skipping older unreadable history manifest ${msg.id} (newer canonical $newestVerifiedId already verified)")
                        } else {
                            cloudManifestLoaded = false
                            verificationDetail.value = "History manifest download/decode · ${msg.id}"
                            scheduleManifestRetry(slot, chatId) { loadAllDriveItems(chatId) }
                        }
                    }
                    return@launch
                }
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return@launch
                synchronized(manifestLock) {
                    if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return@launch
                    currentManifest = mergeManifests(currentManifest, parsed)
                    readPrimaryManifestFileIds = readPrimaryManifestFileIds + msg.id
                    saveLocalManifest()
                }
                syncVirtualFoldersToDb(immediate = true)
                reconcileTrashStatesInDb()
            } catch (e: Exception) {
                Log.w("DriveRepo", "Late manifest file ${msg.id} merge failed: ${e.message}")
            } finally {
                pendingDiscoveredManifestFileIds.remove(msg.id)
            }
        }
    }

    private fun sanitizeManifest(manifest: TeleDriveManifest): TeleDriveManifest {
        val recoveredIds = manifest.virtualFolders.values
            .filter { it.name.startsWith("Recovered_") }
            .map { it.id }
            .toSet()

        val updatedDeletedIds = manifest.deletedFolderIds.toMutableMap()
        val nowSec = System.currentTimeMillis() / 1000
        recoveredIds.forEach { id ->
            updatedDeletedIds[id] = nowSec
        }

        val cleanFolders = mutableMapOf<String, VirtualFolder>()
        manifest.virtualFolders.forEach { (id, vf) ->
            val deletedAt = updatedDeletedIds[id]
            val isDeleted = deletedAt != null && vf.createdAt <= deletedAt
            if (!isDeleted && !vf.name.startsWith("Recovered_")) {
                cleanFolders[id] = vf
            }
        }

        // Restore any folder whose parentId was a Recovered_ folder back to root "0"
        val finalFolders = cleanFolders.mapValues { (_, vf) ->
            if (vf.parentId.startsWith("vf_") && vf.parentId in recoveredIds) {
                vf.copy(parentId = "0")
            } else {
                vf
            }
        }

        val cleanMappings = manifest.fileMappings.mapValues { (_, targetVfId) ->
            if (targetVfId in recoveredIds) "0" else targetVfId
        }

        return manifest.copy(
            virtualFolders = finalFolders,
            fileMappings = cleanMappings,
            deletedFolderIds = updatedDeletedIds
        )
    }

    private fun mergeManifests(base: TeleDriveManifest, other: TeleDriveManifest): TeleDriveManifest {
        val merged = ManifestStateLogic.mergeTwo(
            base = base,
            other = other,
            savedMessagesChatId = savedMessagesChatId,
            allowLegacyRestore = false
        )
        val savedId = savedMessagesChatId
        val withPending = if (savedId != 0L && pendingSendMetaMap.isNotEmpty()) {
            val updatedMappings = merged.fileMappings.toMutableMap()
            pendingSendMetaMap.forEach { (chatAndMsgId, meta) ->
                if (chatAndMsgId.slot == activeSlot() && chatAndMsgId.chatId == savedId) {
                    updatedMappings[chatAndMsgId.messageId.toString()] = meta.virtualFolderId
                }
            }
            merged.copy(fileMappings = updatedMappings)
        } else {
            merged
        }
        return ManifestStateLogic.withChecksum(sanitizeManifest(applyLocalRenames(withPending)))
    }

    fun exportManifestToJson(): String = json.encodeToString(currentManifest)

    fun importManifestFromJson(jsonStr: String): Boolean {
        return try {
            val imported = json.decodeFromString<TeleDriveManifest>(jsonStr)
            // A restored backup is the user's newest decision.
            synchronized(manifestLock) {
                currentManifest = imported.copy(updatedAt = System.currentTimeMillis() / 1000)
                saveLocalManifest()
            }
            saveCloudManifest()
            syncVirtualFoldersToDb()
            // Reset file parents and re-sync to apply imported mappings
            scope.launch {
                driveDao.resetAllFileVirtualParents()
                fetchFiles()
            }
            true
        } catch (e: Exception) { false }
    }

    fun fetchCloudBackups(onResult: (List<CloudBackup>) -> Unit) {
        if (savedMessagesChatId == 0L) {
            onResult(emptyList())
            return
        }
        val searchRequest = TdApi.SearchChatMessages()
        searchRequest.chatId = savedMessagesChatId
        searchRequest.query = MANIFEST_BACKUP_PREFIX
        searchRequest.limit = 50
        
        telegramClient.send(searchRequest) { result ->
            val foundMessages = searchResultMessages(result)?.first
            if (foundMessages != null) {
                val backups = foundMessages.mapNotNull { msg ->
                    when (val content = msg.content) {
                        is TdApi.MessageText -> {
                            if (content.text.text.startsWith(MANIFEST_BACKUP_PREFIX)) {
                                val text = content.text.text
                                val jsonStartIndex = text.indexOf('{')
                                if (jsonStartIndex != -1) {
                                    try {
                                        val manifest = json.decodeFromString<TeleDriveManifest>(text.substring(jsonStartIndex))
                                        CloudBackup(msg.id, msg.date.toLong() * 1000, manifest.virtualFolders.size)
                                    } catch (e: Exception) { null }
                                } else null
                            } else null
                        }
                        is TdApi.MessageDocument -> {
                            val caption = content.caption?.text ?: ""
                            if (caption.startsWith(MANIFEST_BACKUP_PREFIX)) {
                                val count = Regex("\\|folders:(\\d+)").find(caption)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                                CloudBackup(msg.id, msg.date.toLong() * 1000, count)
                            } else null
                        }
                        else -> null
                    }
                }
                onResult(backups)
            } else {
                onResult(emptyList())
            }
        }
    }

    fun restoreManifestFromMessage(messageId: Long, onResult: (Boolean) -> Unit) {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val chatId = savedMessagesChatId
        val tracker = com.awd.teledrive.core.diagnostics.OperationTracker(
            type = com.awd.teledrive.core.diagnostics.OpType.RESTORE,
            rawSlot = slot,
            sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.SAVED,
            destKind = com.awd.teledrive.core.diagnostics.LocationKind.FOLDER,
            context = context
        )
        scope.launch {
            val result = sendForAccount(slot, TdApi.GetMessage(chatId, messageId))
            if (result !is TdApi.Message) {
                tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "get_message_failed", failStage = "fetch")
                onResult(false)
                return@launch
            }
            val rawText: String? = when (val content = result.content) {
                is TdApi.MessageText -> content.text.text
                is TdApi.MessageDocument -> readManifestFile(result, slot)
                else -> null
            }
            val jsonStartIndex = rawText?.indexOf('{') ?: -1
            if (rawText == null || jsonStartIndex == -1) {
                tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "invalid_manifest_payload", failStage = "parse")
                onResult(false)
                return@launch
            }
            try {
                val imported = json.decodeFromString<TeleDriveManifest>(rawText.substring(jsonStartIndex))
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) {
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL, cancelStage = "slot_changed")
                    onResult(false)
                    return@launch
                }
                synchronized(manifestLock) {
                    currentManifest = imported.copy(updatedAt = System.currentTimeMillis() / 1000)
                    saveLocalManifest()
                }
                saveCloudManifest()
                syncVirtualFoldersToDb()
                driveDao.resetAllFileVirtualParents()
                fetchFiles()
                tracker.finish(
                    com.awd.teledrive.core.diagnostics.OpOutcome.OK,
                    items = imported.virtualFolders.size,
                    successCount = imported.virtualFolders.size
                )
                onResult(true)
            } catch (e: Exception) {
                CrashLog.recordNonFatal("restore_manifest", e, slot)
                tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = e.javaClass.simpleName, failStage = "apply")
                onResult(false)
            }
        }
    }

    fun createManualCloudBackup() {
        if (!cloudManifestLoaded) {
            scope.launch(Dispatchers.Main) { Toast.makeText(context, R.string.sync_verifying_wait, Toast.LENGTH_LONG).show() }
            fetchCloudManifest()
            return
        }
        val chatId = savedMessagesChatId
        if (chatId == 0L) return
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val (manifestJson, folderCount) = synchronized(manifestLock) {
            json.encodeToString(currentManifest) to currentManifest.virtualFolders.size
        }
        val ts = System.currentTimeMillis()
        val text = "$MANIFEST_BACKUP_PREFIX$ts\n\n$manifestJson"
        val tracker = com.awd.teledrive.core.diagnostics.OperationTracker(
            type = com.awd.teledrive.core.diagnostics.OpType.BACKUP,
            rawSlot = slot,
            sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.FOLDER,
            destKind = com.awd.teledrive.core.diagnostics.LocationKind.SAVED,
            itemCount = folderCount,
            totalBytes = manifestJson.length.toLong(),
            context = context
        )
        if (text.length <= MAX_MANIFEST_TEXT) {
            val formatted = TdApi.FormattedText(text, emptyArray())
            telegramClient.sendToSlot(slot, TdApi.SendMessage(chatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true))) { res ->
                if (res is TdApi.Error) {
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "TdError", errorCode = res.code, failStage = "send_text")
                } else {
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.OK, items = folderCount, successCount = folderCount)
                }
            }
        } else {
            scope.launch(Dispatchers.IO) {
                val dir = File(context.cacheDir, "manifest_upload").apply { mkdirs() }
                dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 10 * 60_000L }?.forEach { it.delete() }
                val file = File(dir, "teledrive_backup_${ts}.json")
                runCatching { file.writeText(manifestJson) }.onFailure {
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = it.javaClass.simpleName, failStage = "stage_file")
                    return@launch
                }
                val caption = "$MANIFEST_BACKUP_PREFIX$ts|folders:$folderCount"
                val content = TdApi.InputMessageDocument(
                    TdApi.InputFileLocal(file.absolutePath),
                    null,
                    true,
                    TdApi.FormattedText(caption, emptyArray())
                )
                val sent = sendForAccount(slot, TdApi.SendMessage(chatId, null, null, null, null, content))
                if (sent is TdApi.Error) {
                    Log.e("DriveRepo", "Manual backup file upload failed: ${sent.message}")
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "TdError", errorCode = sent.code, failStage = "send_doc")
                } else {
                    tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.OK, items = folderCount, successCount = folderCount)
                }
            }
        }
    }

    private fun resolveTargetChatForVirtualParent(parentId: String): Long {
        var targetChat: Long = savedMessagesChatId
        var currentPid = parentId
        val visited = mutableSetOf<String>()
        var depth = 0
        while (currentPid != "0" && currentPid.isNotEmpty() && depth < 250 && visited.add(currentPid)) {
            if (currentPid.startsWith("vf_")) {
                currentPid = currentManifest.virtualFolders[currentPid]?.parentId ?: "0"
            } else {
                targetChat = currentPid.toLongOrNull() ?: savedMessagesChatId
                break
            }
            depth++
        }
        return targetChat
    }

    private fun isVirtualFolderOrAncestorTrashed(virtualId: String?): Long? {
        if (virtualId.isNullOrEmpty() || virtualId == "0") return null
        var current: String = virtualId
        val visited = mutableSetOf<String>()
        var depth = 0
        while (current.isNotEmpty() && current != "0" && depth < 100 && visited.add(current)) {
            currentManifest.trashedFolderIds[current]?.let { return it }
            if (current.startsWith("vf_")) {
                currentManifest.deletedFolderIds[current]?.let { return it * 1000L }
                val vf = currentManifest.virtualFolders[current]
                current = vf?.parentId ?: "0"
            } else {
                break
            }
            depth++
        }
        return null
    }

    private fun isEntityInActiveDrive(
        entity: DriveItemEntity,
        allFoldersById: Map<Long, DriveItemEntity>,
        allVirtualFoldersById: Map<String, DriveItemEntity>
    ): Boolean {
        if (entity.isTrashed) return false
        if (savedMessagesChatId != 0L && entity.parentChatId == 0L) return false

        if (entity.isFolder) {
            if (entity.isVirtual) {
                val vid = entity.virtualId ?: return false
                if (entity.name.startsWith("Recovered_")) return false
                if (currentManifest.deletedFolderIds.containsKey(vid)) return false
                if (currentManifest.trashedFolderIds.containsKey(vid)) return false
                if (isVirtualFolderOrAncestorTrashed(vid) != null) return false
                if (currentManifest.virtualFolders.isNotEmpty() && !currentManifest.virtualFolders.containsKey(vid)) return false
                var curParent = currentManifest.virtualFolders[vid]?.parentId ?: entity.virtualParentId ?: "0"
                val visited = mutableSetOf(vid)
                var depth = 0
                while (curParent.isNotEmpty() && curParent != "0" && depth < 100 && visited.add(curParent)) {
                    if (curParent.startsWith("vf_")) {
                        if (currentManifest.deletedFolderIds.containsKey(curParent)) return false
                        if (currentManifest.trashedFolderIds.containsKey(curParent)) return false
                        val parentDb = allVirtualFoldersById[curParent]
                        if (parentDb != null && parentDb.isTrashed) return false
                        val parentManifest = currentManifest.virtualFolders[curParent]
                        if (parentManifest == null && parentDb == null) return false
                        curParent = parentManifest?.parentId ?: parentDb?.virtualParentId ?: "0"
                    } else {
                        val chatId = curParent.toLongOrNull()
                        if (chatId != null && chatId != 0L && chatId != savedMessagesChatId) {
                            if (currentManifest.trashedFolderIds.containsKey(chatId.toString())) return false
                            val chFolder = allFoldersById[chatId]
                            if (chFolder != null && chFolder.isTrashed) return false
                        }
                        break
                    }
                    depth++
                }
            } else {
                if (currentManifest.trashedFolderIds.containsKey(entity.id.toString())) return false
            }
            return true
        } else {
            if (currentManifest.trashedFileIds.containsKey("${entity.parentChatId}_${entity.id}")) return false
            if (entity.parentChatId == savedMessagesChatId && currentManifest.trashedFileIds.containsKey("0_${entity.id}")) return false
            if (currentManifest.trashedFolderIds.containsKey(entity.parentChatId.toString())) return false

            if (savedMessagesChatId != 0L && entity.parentChatId != 0L && entity.parentChatId != savedMessagesChatId) {
                val parentChannel = allFoldersById[entity.parentChatId]
                if (parentChannel == null || parentChannel.isTrashed) return false
            } else if (entity.parentChatId != 0L) {
                val parentChannel = allFoldersById[entity.parentChatId]
                if (parentChannel != null && parentChannel.isTrashed) return false
            }

            val vPid = entity.virtualParentId
            if (!vPid.isNullOrEmpty() && vPid != "0" && vPid != entity.parentChatId.toString()) {
                if (isVirtualFolderOrAncestorTrashed(vPid) != null) return false
                var curParent: String = vPid
                var visited: MutableSet<String>? = null
                var depth = 0
                while (curParent.isNotEmpty() && curParent != "0" && depth < 1000) {
                    if (depth > 0) {
                        val set = visited ?: HashSet<String>(4).also { set ->
                            set.add(vPid)
                            visited = set
                        }
                        if (!set.add(curParent)) break
                    }
                    if (curParent.startsWith("vf_")) {
                        if (currentManifest.deletedFolderIds.containsKey(curParent)) return false
                        if (currentManifest.trashedFolderIds.containsKey(curParent)) return false
                        val parentDb = allVirtualFoldersById[curParent]
                        if (parentDb != null && parentDb.isTrashed) return false
                        val parentManifest = currentManifest.virtualFolders[curParent]
                        if (parentManifest == null && parentDb == null) return false
                        curParent = parentManifest?.parentId ?: parentDb?.virtualParentId ?: "0"
                    } else {
                        val chatId = curParent.toLongOrNull()
                        if (chatId != null && chatId != 0L && chatId != savedMessagesChatId) {
                            if (currentManifest.trashedFolderIds.containsKey(chatId.toString())) return false
                            val chFolder = allFoldersById[chatId]
                            if (chFolder != null && chFolder.isTrashed) return false
                        }
                        break
                    }
                    depth++
                }
            }
            return true
        }
    }

    /**
     * Brings the trash and star state of every row in line with the manifest. The trash only holds
     * what a user put there (or what lies in a folder a user put there): an item whose folder is not
     * known yet is never moved to the trash, it simply waits until its folder has been read.
     */
    private suspend fun reconcileTrashStatesInDb() {
        trashMutex.withLock { reconcileLocked() }
    }

    private suspend fun reconcileLocked() {
        val slot = activeSlot()
        val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()
        try {
            if (savedMessagesChatId != 0L) {
                driveDao.cleanupZeroChatPhysicalFolders(savedMessagesChatId)
                driveDao.cleanupAllZeroChatItems(savedMessagesChatId)
            }
            val allItems = driveDao.getAllItemsSync()
            if (allItems.isEmpty()) return
            val items = currentItems()
            // Rows only leave the trash once the cloud manifest was read in this run: a local copy
            // that failed to load must not empty the trash.
            val mayUntrash = cloudManifestLoaded
            val trashUpdates = ArrayList<DriveDao.TrashStateUpdate>()
            val starUpdates = ArrayList<DriveDao.StarStateUpdate>()
            for (item in allItems) {
                val trashedTime: Long? = if (item.isFolder) {
                    if (item.isVirtual) item.virtualId?.let { isVirtualFolderOrAncestorTrashed(it) }
                    else currentManifest.trashedFolderIds[item.id.toString()]
                } else {
                    derivedFileTrashTime(item.parentChatId, item.id, item.virtualParentId, item.splitGroupId)
                }
                if (trashedTime != null && (!item.isTrashed || item.trashedAt != trashedTime)) {
                    trashUpdates.add(DriveDao.TrashStateUpdate(item.id, item.parentChatId, true, trashedTime))
                } else if (trashedTime == null && item.isTrashed && mayUntrash) {
                    trashUpdates.add(DriveDao.TrashStateUpdate(item.id, item.parentChatId, false, null))
                }
                val key = entityMarkKey(item) ?: continue
                val star = ItemMarksLogic.starState(items[key])
                if (star != null && star != item.isStarred) {
                    starUpdates.add(DriveDao.StarStateUpdate(item.id, item.parentChatId, star))
                }
            }
            if (slot != activeSlot()) return
            if (!cloudManifestLoaded) trashUpdates.removeAll { !it.isTrashed }
            if (trashUpdates.isNotEmpty() || starUpdates.isNotEmpty()) {
                driveDao.batchApplyReconciledStates(trashUpdates, starUpdates)
            }
        } catch (e: Exception) {
            Log.e("DriveRepo", "Error reconciling trash states in DB: ${e.message}")
        }
    }

    private fun buildVirtualFolderEntity(vf: VirtualFolder): DriveItemEntity {
        val targetChat = resolveTargetChatForVirtualParent(vf.parentId)
        val finalVirtualParentId = if (
            vf.parentId.startsWith("vf_") &&
            !currentManifest.deletedFolderIds.containsKey(vf.parentId)
        ) {
            vf.parentId
        } else {
            "0"
        }
        val deterministicId = vf.id.replace("vf_", "").filter { it.isDigit() }.toLongOrNull()
            ?: (vf.id.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL)

        val trashedTime = currentManifest.trashedFolderIds[vf.id]
            ?: isVirtualFolderOrAncestorTrashed(vf.id)
        return DriveItemEntity(
            id = deterministicId,
            name = vf.name,
            size = 0,
            mimeType = "virtual_folder",
            telegramFileId = 0,
            parentChatId = targetChat,
            isFolder = true,
            isVirtual = true,
            virtualId = vf.id,
            virtualParentId = finalVirtualParentId,
            createdAt = vf.createdAt * 1000,
            isStarred = ItemMarksLogic.isStarred(currentItems()[ItemMarksLogic.vfKey(vf.id)]),
            isSecure = vf.isSecure,
            isTrashed = trashedTime != null,
            trashedAt = trashedTime
        )
    }

    private fun buildVirtualFolderEntities(): List<DriveItemEntity> {
        val vFolders = currentManifest.virtualFolders.values
            .filter { !it.name.startsWith("Recovered_") && !currentManifest.deletedFolderIds.containsKey(it.id) }
            .toList()
        return vFolders.map { buildVirtualFolderEntity(it) }
    }

    private fun syncVirtualFoldersToDb(immediate: Boolean = false) {
        if (immediate) {
            virtualFolderSyncJob?.cancel()
            virtualFolderSyncJob = scope.launch {
                if (savedMessagesChatId != 0L) {
                    driveDao.cleanupZeroChatPhysicalFolders(savedMessagesChatId)
                    driveDao.cleanupAllZeroChatItems(savedMessagesChatId)
                }
                val entities = buildVirtualFolderEntities()
                driveDao.syncVirtualFolders(entities, allowUntrash = cloudManifestLoaded)
                reconcileTrashStatesInDb()
            }
            return
        }
        virtualFolderSyncJob?.cancel()
        virtualFolderSyncJob = scope.launch {
            kotlinx.coroutines.delay(120L)
            if (savedMessagesChatId != 0L) {
                driveDao.cleanupZeroChatPhysicalFolders(savedMessagesChatId)
                driveDao.cleanupAllZeroChatItems(savedMessagesChatId)
            }
            val entities = buildVirtualFolderEntities()
            driveDao.syncVirtualFolders(entities, allowUntrash = cloudManifestLoaded)
            reconcileTrashStatesInDb()
        }
    }

    fun createVirtualFolder(name: String, parentId: String = "0", isSecure: Boolean = false) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val id = "vf_${System.nanoTime()}"
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000
        val folder = VirtualFolder(id, trimmed, parentId, nowSec, "virtual_folder", isSecure, updatedAt = nowSec)
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val targetChat = resolveTargetChatForVirtualParent(parentId)
        val finalVirtualParentId = if (
            parentId.startsWith("vf_") &&
            !currentManifest.deletedFolderIds.containsKey(parentId)
        ) {
            parentId
        } else {
            "0"
        }
        val deterministicId = id.replace("vf_", "").filter { it.isDigit() }.toLongOrNull()
            ?: (id.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL)

        // Show immediately on the very next frame — zero wait for manifestLock, Room, or Telegram.
        if (!isSecure) {
            val optimistic = OptimisticHomeFolder(
                tempKey = id,
                slot = slot,
                targetChatId = targetChat,
                targetVirtualParentId = finalVirtualParentId,
                folder = DriveItem.Folder(
                    id = deterministicId,
                    parentChatId = targetChat,
                    name = trimmed,
                    telegramChatId = 0L,
                    isStarred = false,
                    isVirtual = true,
                    virtualId = id,
                    virtualParentId = finalVirtualParentId,
                    isSecure = false,
                    createdAt = nowMs,
                    isCreating = false
                )
            )
            _optimisticFolders.update { it + optimistic }
        }

        // Persist manifest, Room row, and Telegram sync off the main thread.
        scope.launch {
            val entity = synchronized(manifestLock) {
                val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                updatedFolders[id] = folder
                currentManifest = currentManifest.copy(virtualFolders = updatedFolders, updatedAt = nowSec)
                saveLocalManifest()
                buildVirtualFolderEntity(folder)
            }
            driveDao.insertItems(listOf(entity))

            // Send distributed metadata message and track its ID
            if (savedMessagesChatId != 0L) {
                val metaJson = json.encodeToString(folder)
                val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
                telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
                    if (result is TdApi.Message) {
                        synchronized(manifestLock) {
                            val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                            updatedMetaIds[id] = result.id
                            currentManifest = currentManifest.copy(folderMetadataIds = updatedMetaIds)
                            saveLocalManifest()
                            saveCloudManifest() // Save manifest after we have the message ID
                        }
                    }
                }
            } else {
                saveCloudManifest()
            }
        }
    }

    // ---- Item marks: trash, stars and file places with times (kept in the cloud manifest) ----

    @Volatile private var legacyItemsCache: Pair<TeleDriveManifest, Map<String, ItemMarks>>? = null

    private fun currentItems(m: TeleDriveManifest = currentManifest): Map<String, ItemMarks> {
        if (m.stateVersion >= 2) return m.items
        legacyItemsCache?.let { if (it.first === m) return it.second }
        val converted = ItemMarksLogic.fromLegacyTrash(m.trashedFileIds, m.trashedFolderIds)
        legacyItemsCache = m to converted
        return converted
    }

    /** True when a virtual folder is known and lives in [chatId] (its chain of parents ends there). */
    private fun virtualFolderLivesIn(virtualId: String, chatId: Long): Boolean {
        if (!currentManifest.virtualFolders.containsKey(virtualId)) return false
        val chat = if (chatId == 0L) savedMessagesChatId else chatId
        return resolveTargetChatForVirtualParent(virtualId) == chat
    }

    private fun itemMark(key: String): ItemMarks? = currentItems()[key]

    private fun fileMarkKey(chatId: Long, messageId: Long): String =
        ItemMarksLogic.fileKey(if (chatId == 0L) savedMessagesChatId else chatId, messageId)

    private fun itemMarkKey(item: DriveItem): String = when (item) {
        is DriveItem.File -> fileMarkKey(item.parentChatId, item.id)
        is DriveItem.Folder -> if (item.isVirtual && item.virtualId != null) ItemMarksLogic.vfKey(item.virtualId)
            else ItemMarksLogic.chatKey(item.telegramChatId)
    }

    private fun entityMarkKey(e: DriveItemEntity): String? = when {
        e.isFolder && e.isVirtual -> e.virtualId?.let { ItemMarksLogic.vfKey(it) }
        e.isFolder -> ItemMarksLogic.chatKey(e.id)
        else -> fileMarkKey(e.parentChatId, e.id)
    }

    /** Changes item marks and keeps the plain trash lists (read by older versions) in step. */
    private fun updateItemMarks(change: (MutableMap<String, ItemMarks>) -> Unit) {
        synchronized(manifestLock) {
            val cur = currentManifest
            val m = currentItems(cur).toMutableMap()
            change(m)
            val items = ItemMarksLogic.compact(m)
            val nextTrashedFolders = ItemMarksLogic.trashedFolders(items)
            currentManifest = cur.copy(
                stateVersion = 2,
                items = items,
                trashedFileIds = ItemMarksLogic.trashedFiles(items),
                trashedFolderIds = if (nextTrashedFolders == cur.trashedFolderIds) cur.trashedFolderIds else nextTrashedFolders,
                updatedAt = maxOf(cur.updatedAt, System.currentTimeMillis() / 1000)
            )
            saveLocalManifest()
        }
    }

    /**
     * O(delta) incremental item-marks update: modifies only [keys] in `items`, `trashedFileIds`,
     * and `trashedFolderIds` without scanning or copying untouched entries. For single-file trash,
     * `trashedFolderIds` is reused by reference and `_folderStructureVersion` is NOT bumped.
     */
    private fun updateItemMarksDelta(
        keys: Collection<String>,
        transform: (String, ItemMarks?) -> ItemMarks?
    ) {
        if (keys.isEmpty()) return
        synchronized(manifestLock) {
            val cur = currentManifest
            val baseItems = if (cur.stateVersion >= 2) cur.items else currentItems(cur)
            val baseTrashedFiles = if (cur.stateVersion >= 2) cur.trashedFileIds else ItemMarksLogic.trashedFiles(baseItems)
            val baseTrashedFolders = if (cur.stateVersion >= 2) cur.trashedFolderIds else ItemMarksLogic.trashedFolders(baseItems)
            val res = ItemMarksLogic.applyIncrementalDelta(
                currentItems = baseItems,
                currentTrashedFiles = baseTrashedFiles,
                currentTrashedFolders = baseTrashedFolders,
                keys = keys,
                transform = transform
            )
            if (!res.changed && cur.stateVersion >= 2) return
            currentManifest = cur.copy(
                stateVersion = 2,
                items = res.items,
                trashedFileIds = res.trashedFileIds,
                trashedFolderIds = res.trashedFolderIds,
                updatedAt = maxOf(cur.updatedAt, System.currentTimeMillis() / 1000)
            )
            saveLocalManifest()
        }
    }

    private fun legacyFileKeyToMark(k: String): String? =
        ItemMarksLogic.parseChatMessageKey(k)?.let { (c, id) -> fileMarkKey(c, id) }

    private fun legacyFolderKeyToMark(k: String): String? = when {
        k.startsWith("vf_") -> ItemMarksLogic.vfKey(k)
        k.toLongOrNull() != null -> ItemMarksLogic.chatKey(k.toLong())
        else -> null
    }

    /** Trash time of a file from the marks: its own entry, its channel folder or a trashed/deleted folder above it. */
    private fun derivedFileTrashTime(chatId: Long, messageId: Long, virtualParentId: String?, splitGroupId: String? = null): Long? {
        val chat = if (chatId == 0L) savedMessagesChatId else chatId
        val own = currentManifest.trashedFileIds["${chat}_$messageId"]
            ?: (if (chat == savedMessagesChatId) currentManifest.trashedFileIds["0_$messageId"] else null)
        if (own != null) return own
        if (!splitGroupId.isNullOrEmpty()) {
            val master = currentManifest.splitFileMasters[splitGroupId]
            master?.partMessageIds?.forEach { partId ->
                currentManifest.trashedFileIds["${chat}_$partId"]?.let { return it }
            }
        }
        return (if (chat != savedMessagesChatId) currentManifest.trashedFolderIds[chat.toString()] else null)
            ?: isVirtualFolderOrAncestorTrashed(virtualParentId)
    }

    /** Stars of this phone from before stars were kept in the cloud, copied once into the marks. */
    private suspend fun migrateLocalStarsOnce() {
        val prefKey = "stars_in_cloud_v1"
        if (manifestPrefs.getBoolean(prefKey, false)) return
        try {
            val starred = driveDao.getStarredItemsSync()
            if (starred.isNotEmpty()) {
                val now = System.currentTimeMillis()
                updateItemMarks { m ->
                    starred.forEach { e ->
                        val key = entityMarkKey(e) ?: return@forEach
                        if (ItemMarksLogic.starState(m[key]) == null) m[key] = ItemMarksLogic.starred(m[key], true, now)
                    }
                }
            }
            manifestPrefs.edit().putBoolean(prefKey, true).apply()
        } catch (e: Exception) {
            Log.w("DriveRepo", "Star migration failed: ${e.message}")
        }
    }

    private fun saveCloudManifest(localAlreadySaved: Boolean = false) {
        if (!localAlreadySaved) saveLocalManifest()
        if (savedMessagesChatId == 0L) return
        if (!cloudManifestLoaded) {
            // Never write before the cloud manifest was read: an empty or partial manifest from a
            // fresh install would replace folders and the trash kept in the cloud.
            if (!saveAfterLoadPending) {
                saveAfterLoadPending = true
                fetchCloudManifest()
            }
            return
        }
        // Several changes in a row are coalesced into one cloud upload (2.5s window).
        val requestedSlot = activeSlot()
        cloudSaveJob?.cancel()
        cloudSaveJob = scope.launch {
            kotlinx.coroutines.delay(2_500L)
            try {
                cloudManifestFetchMutex.withLock {
                    if (activeSlot() != requestedSlot) return@withLock
                    if (cloudManifestLoaded) writeCloudManifestNow() else saveAfterLoadPending = true
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("DriveRepo", "Cloud manifest save failed: ${t.message}", t)
            }
        }
    }

    private fun mergeConfirmedManifestReceipts(newReceipts: Set<String>) {
        if (newReceipts.isEmpty()) return
        val existing = manifestPrefs.getStringSet("confirmed_manifest_inputs", emptySet()).orEmpty()
        val merged = LinkedHashSet<String>(existing.size + newReceipts.size).apply {
            addAll(existing)
            addAll(newReceipts)
        }
        val capped = if (merged.size > 64) merged.toList().takeLast(64).toSet() else merged
        manifestPrefs.edit().putStringSet("confirmed_manifest_inputs", capped).apply()
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun writeCloudManifestNow() {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val chatId = savedMessagesChatId
        if (chatId == 0L || !cloudManifestLoaded) return
        // Beta.6 global flood gate: never send manifest RPCs while Telegram flood pause is active.
        val activeFlood = telegramSendGate.activeWaitStatus(slot)
        if (activeFlood != null && !activeFlood.isCoolDown) {
            if (activeFlood.remainingSec <= 15) {
                telegramSendGate.awaitGlobalFloodGateOnly(slot) { activeSlot() != slot }
            } else {
                CrashLog.record("manifest_sync deferred_flood rem_s=${activeFlood.remainingSec}")
                return
            }
        }
        val inputs = mergedFiles
        val corruptToPrune = corruptManifestIdsToPrune
        val (rawSnapshot, curManifestMsgId, prevFileIds, prevTextIds) = synchronized(manifestLock) {
            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return
            Quad(
                currentManifest,
                manifestMessageId,
                readPrimaryManifestFileIds,
                readPrimaryTextManifestIds
            )
        }
        // Compute checksum OFF manifestLock and stamp silently so cloud upload never re-triggers UI flows.
        val computedChecksum = ManifestStateLogic.computeChecksum(rawSnapshot)
        val snapshot = if (computedChecksum != rawSnapshot.stateChecksum) {
            updateManifestChecksumSilently(rawSnapshot, computedChecksum)
            rawSnapshot.copy(stateChecksum = computedChecksum)
        } else {
            rawSnapshot
        }

        // Stream manifest JSON directly to a temp file so large manifests never allocate a multi-MB String + ByteArray.
        val dir = File(context.cacheDir, "manifest_upload").apply { mkdirs() }
        // C-01: Never sweep an actively uploading manifest temp file.
        dir.listFiles()?.filter {
            it.absolutePath !in activeManifestUploadFiles &&
                System.currentTimeMillis() - it.lastModified() > 10 * 60_000L
        }?.forEach { it.delete() }
        val file = File(dir, "$MANIFEST_FILE_PREFIX${System.currentTimeMillis()}.json")
        val streamedOk = runCatching {
            java.io.FileOutputStream(file).use { out ->
                val bos = java.io.BufferedOutputStream(out, 16 * 1024)
                json.encodeToStream(snapshot, bos)
                bos.flush()
                out.flush()
            }
            file.isFile && file.length() > 0L
        }.getOrDefault(false)
        if (!streamedOk) {
            runCatching { file.delete() }
            CrashLog.record("manifest_sync stream_fail folders=${snapshot.virtualFolders.size}")
            return
        }
        CrashLog.record("manifest_sync write_start folders=${snapshot.virtualFolders.size} bytes=${file.length()}")

        suspend fun cleanup(obsolete: Set<Long>) {
            if (activeSlot() != slot || !cloudManifestLoaded || obsolete.isEmpty()) return
            val deleted = deleteMessagesConfirmed(slot, chatId, obsolete.toList())
            val remaining = obsolete - deleted
            if (activeSlot() == slot) {
                corruptManifestIdsToPrune = corruptManifestIdsToPrune - deleted
            }
            if (remaining.isNotEmpty() && activeSlot() == slot) {
                verificationDetail.value = "Cleanup pending · ${remaining.joinToString()}"
                readPrimaryManifestFileIds = readPrimaryManifestFileIds + remaining.intersect(prevFileIds)
                readPrimaryTextManifestIds = readPrimaryTextManifestIds + remaining.intersect(prevTextIds)
            }
        }

        val maxJsonForText = MAX_MANIFEST_TEXT - MANIFEST_PREFIX.length - 2
        if (file.length() <= maxJsonForText.toLong()) {
            val manifestJson = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            runCatching { file.delete() }
            if (manifestJson == null) return
            val text = "$MANIFEST_PREFIX\n\n$manifestJson"
            if (text.length <= MAX_MANIFEST_TEXT) {
                val formatted = TdApi.FormattedText(text, emptyArray())
                if (curManifestMsgId != 0L) {
                    val edited = sendForAccount(slot, TdApi.EditMessageText(chatId, curManifestMsgId, null, TdApi.InputMessageText(formatted, null, true)))
                    if ((edited is TdApi.Message && edited.sendingState == null && edited.chatId == chatId) ||
                        (edited is TdApi.Error && edited.message.contains("MESSAGE_NOT_MODIFIED", ignoreCase = true))) {
                        val receipts = inputs.filter { it.id in prevFileIds }
                            .map { it.receipt(curManifestMsgId, snapshot.stateChecksum) }.toSet()
                        mergeConfirmedManifestReceipts(receipts)
                        val obsolete = (prevFileIds + prevTextIds + corruptToPrune) - curManifestMsgId
                        if (obsolete.isNotEmpty() && accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                            readPrimaryManifestFileIds = emptySet()
                            readPrimaryTextManifestIds = setOf(curManifestMsgId)
                            cleanup(obsolete)
                        }
                        maybeScheduleAutoBackup(slot, chatId)
                        return
                    }
                }
                val response = sendForAccount(slot, TdApi.SendMessage(chatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true)))
                val sent = (response as? TdApi.Message)?.let { confirmSentMessage(chatId, it, 60_000L, slot) }
                if (sent != null && accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                    var msgIdToPersist = 0L
                    var savedChatToPersist = 0L
                    synchronized(manifestLock) {
                        if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                            manifestMessageId = sent.id
                            msgIdToPersist = sent.id
                            savedChatToPersist = savedMessagesChatId
                            val receipts = inputs.filter { it.id in prevFileIds }
                                .map { it.receipt(sent.id, snapshot.stateChecksum) }.toSet()
                            mergeConfirmedManifestReceipts(receipts)
                            readPrimaryManifestFileIds = emptySet()
                            readPrimaryTextManifestIds = setOf(sent.id)
                        }
                    }
                    persistManifestScalarPrefs(slot, msgIdToPersist, savedChatToPersist)
                    val obsolete = (prevFileIds + prevTextIds + corruptToPrune) - sent.id
                    cleanup(obsolete)
                    maybeScheduleAutoBackup(slot, chatId)
                }
                return
            }
            // UTF-16 char length exceeded text limit even though byte size looked close: re-stream to file.
            val rewritten = runCatching { file.writeText(manifestJson); true }.getOrDefault(false)
            if (!rewritten) return
        }
        // Too long for a text message (4096 characters): store it as a small JSON document.
        // Older primary manifest files AND obsolete primary text manifests are removed ONLY AFTER
        // Telegram confirms this new canonical file message was stored.
        activeManifestUploadFiles.add(file.absolutePath)
        try {
            val content = TdApi.InputMessageDocument(
                TdApi.InputFileLocal(file.absolutePath),
                null,
                true,
                TdApi.FormattedText("$MANIFEST_PREFIX file", emptyArray())
            )
            val response = sendForAccount(slot, TdApi.SendMessage(chatId, null, null, null, null, content))
            val sent = (response as? TdApi.Message)?.let { confirmSentMessage(chatId, it, 60_000L, slot) }
            if (sent != null && accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                val obsolete = (prevFileIds + prevTextIds + corruptToPrune + setOfNotNull(curManifestMsgId.takeIf { it != 0L })) - sent.id
                var savedChatToPersist = 0L
                synchronized(manifestLock) {
                    if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                        manifestMessageId = 0L
                        savedChatToPersist = savedMessagesChatId
                        val receipts = inputs.filter { it.id in prevFileIds }
                            .map { it.receipt(sent.id, snapshot.stateChecksum) }.toSet()
                        mergeConfirmedManifestReceipts(receipts)
                        val remoteId = (sent.content as? TdApi.MessageDocument)?.document?.document?.remote?.uniqueId.orEmpty()
                        val primary = PrimaryFile(sent.id, sent.date, remoteId)
                        mergedFiles = inputs + primary
                        cachedPrimary = primary to snapshot
                        readPrimaryManifestFileIds = setOf(sent.id)
                        readPrimaryTextManifestIds = emptySet()
                    }
                }
                // Persist scalar manifest_message_id=0 without triggering a redundant full JSON re-encode.
                persistManifestScalarPrefs(slot, 0L, savedChatToPersist)
                cleanup(obsolete)
                mergedFiles = mergedFiles.filter { it.id in readPrimaryManifestFileIds }
                maybeScheduleAutoBackup(slot, chatId)
            } else {
                Log.w("DriveRepo", "Manifest file upload unconfirmed, preserving all inputs")
            }
        } finally {
            activeManifestUploadFiles.remove(file.absolutePath)
            runCatching { file.delete() }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /**
     * Keeps up to [ManifestStateLogic.AUTO_BACKUP_KEEP_COUNT] rotating automatic manifest backups in
     * Saved Messages (at most once per 24h when verified state changes). Never deletes user manual backups.
     * Deferred completely off the delete hot path so delete never triggers a backup encode/upload burst.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun maybeScheduleAutoBackup(slot: String, chatId: Long) {
        if (!cloudManifestLoaded || chatId == 0L) return
        if (autoBackupJob?.isActive == true) return
        val prefs = manifestPrefsForSlot(slot)
        val lastAt = prefs.getLong("auto_manifest_backup_at", 0L)
        val nowMs = System.currentTimeMillis()
        // Fast pre-check before touching checksum or allocating anything.
        if (lastAt > 0L && (nowMs - lastAt) < ManifestStateLogic.AUTO_BACKUP_INTERVAL_MS) return

        val msSinceDelete = nowMs - lastDeleteMutationAtMs
        val deferMs = if (lastDeleteMutationAtMs > 0L && msSinceDelete in 0L until 30_000L) {
            (30_000L - msSinceDelete).coerceAtLeast(1_000L)
        } else {
            0L
        }

        autoBackupJob = scope.launch(Dispatchers.IO) {
            var file: File? = null
            try {
                if (deferMs > 0L) {
                    kotlinx.coroutines.delay(deferMs)
                }
                // Re-check delete quiescence after delay so chained deletes never overlap with auto-backup.
                if (inFlightDeleteKeys.isNotEmpty() || (System.currentTimeMillis() - lastDeleteMutationAtMs) < 25_000L) {
                    return@launch
                }
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return@launch
                val rawSnapshot = synchronized(manifestLock) {
                    if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) return@launch
                    currentManifest
                }
                val checksum = ManifestStateLogic.computeChecksum(rawSnapshot)
                val snapshot = if (checksum != rawSnapshot.stateChecksum) rawSnapshot.copy(stateChecksum = checksum) else rawSnapshot
                val freshPrefs = manifestPrefsForSlot(slot)
                val freshLastAt = freshPrefs.getLong("auto_manifest_backup_at", 0L)
                val lastChecksum = freshPrefs.getString("auto_manifest_backup_checksum", "") ?: ""
                val runNowMs = System.currentTimeMillis()
                if (!ManifestStateLogic.shouldRunAutoBackup(snapshot, freshLastAt, lastChecksum, runNowMs)) return@launch

                val folderCount = snapshot.virtualFolders.size
                val dir = File(context.cacheDir, "manifest_upload").apply { mkdirs() }
                file = File(dir, "teledrive_auto_backup_${runNowMs}.json")
                val wrote = runCatching {
                    java.io.FileOutputStream(file).use { out ->
                        val bos = java.io.BufferedOutputStream(out, 16 * 1024)
                        json.encodeToStream(snapshot, bos)
                        bos.flush()
                        out.flush()
                    }
                    file.isFile && file.length() > 0L
                }.getOrDefault(false)
                if (!wrote) return@launch
                val caption = "${ManifestStateLogic.AUTO_BACKUP_PREFIX}$runNowMs|folders:$folderCount"
                val content = TdApi.InputMessageDocument(
                    TdApi.InputFileLocal(file.absolutePath),
                    null,
                    true,
                    TdApi.FormattedText(caption, emptyArray())
                )
                if (!cloudManifestLoaded || slot != activeSlot()) return@launch
                if (telegramSendGate.activeWaitStatus(slot)?.isCoolDown == false) return@launch
                val response = sendForAccount(slot, TdApi.SendMessage(chatId, null, null, null, null, content))
                val sent = (response as? TdApi.Message)?.let { confirmSentMessage(chatId, it, 60_000L, slot) }
                if (sent != null && accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                    freshPrefs.edit()
                        .putLong("auto_manifest_backup_at", runNowMs)
                        .putString("auto_manifest_backup_checksum", snapshot.stateChecksum)
                        .apply()
                    // Rotate only automatic backups, preserving newest 3; never touch user manual backups.
                    val (existingAuto, _) = searchManifestMessagesPaged(
                        slot = slot,
                        chatId = chatId,
                        query = ManifestStateLogic.AUTO_BACKUP_PREFIX,
                        filter = TdApi.SearchMessagesFilterDocument(),
                        maxPages = 2
                    )
                    val autoIds = existingAuto
                        .filter { msg ->
                            val cap = (msg.content as? TdApi.MessageDocument)?.caption?.text.orEmpty()
                            cap.startsWith(ManifestStateLogic.AUTO_BACKUP_PREFIX)
                        }
                        .map { it.id } + sent.id
                    val toPrune = ManifestStateLogic.selectAutoBackupsToPrune(autoIds)
                    if (toPrune.isNotEmpty() && accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot) {
                        toPrune.chunked(100).forEach { chunk ->
                            telegramClient.sendToSlot(slot, TdApi.DeleteMessages(chatId, chunk.toLongArray(), true)) {}
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w("DriveRepo", "Auto manifest backup skipped: ${e.message}")
            } finally {
                runCatching { file?.delete() }
            }
        }
    }

    /** The parts of every big file in the database (rebuilt by every flow that reads all files). */
    @Volatile
    private var latestSplitIndex: SplitGroupIndex = SplitGroupIndex.EMPTY

    private fun buildSplitIndex(files: List<DriveItemEntity>): SplitGroupIndex {
        val parts = files.mapNotNull { f ->
            val g = f.splitGroupId ?: return@mapNotNull null
            SplitGroupIndex.Part(f.parentChatId, g, f.partIndex, f.totalParts, f.size)
        }
        return SplitGroupIndex.build(parts).also { latestSplitIndex = it }
    }

    private fun splitInfo(entity: DriveItemEntity, index: SplitGroupIndex = latestSplitIndex): SplitGroupIndex.Info? {
        val group = entity.splitGroupId ?: return null
        if (entity.totalParts <= 1) return null
        return index.info(
            entity.parentChatId, group, entity.totalParts, entity.size,
            currentManifest.splitFileMasters[group]?.totalSize,
            _splitStatus.value[group]?.totalSize
        )
    }

    /** The size of the whole file: a big file in parts shows one size, never the size of its first part. */
    private fun logicalFileSize(entity: DriveItemEntity, index: SplitGroupIndex = latestSplitIndex): Long =
        splitInfo(entity, index)?.size ?: entity.size

    private fun computeLogicalSize(files: List<DriveItemEntity>, index: SplitGroupIndex = latestSplitIndex): Long {
        var total = 0L
        val seenGroups = mutableSetOf<String>()
        files.forEach { file ->
            if (file.splitGroupId == null) {
                total += file.size
            } else if (seenGroups.add(file.parentChatId.toString() + "|" + file.splitGroupId)) {
                total += logicalFileSize(file, index)
            }
        }
        return total
    }

    private fun collectDescendantVirtualIds(rootVirtualId: String, allFolders: List<DriveItemEntity> = emptyList()): Set<String> {
        val childrenByParent = HashMap<String, MutableSet<String>>()
        allFolders.forEach { folder ->
            if (folder.isVirtual && folder.virtualId != null) {
                val pid = folder.virtualParentId ?: "0"
                childrenByParent.getOrPut(pid) { LinkedHashSet() }.add(folder.virtualId)
            }
        }
        currentManifest.virtualFolders.values.forEach { vf ->
            val pid = vf.parentId.ifBlank { "0" }
            childrenByParent.getOrPut(pid) { LinkedHashSet() }.add(vf.id)
        }
        return IterativeVirtualFolderTree.collectDescendantsBfs(rootVirtualId, childrenByParent)
    }

    private inner class FolderStatsIndex(
        allFiles: List<DriveItemEntity>,
        allFolders: List<DriveItemEntity>,
        override val splits: SplitGroupIndex = latestSplitIndex
    ) : FolderStatsLookup {
        private val filesByVirtualParent: Map<String, List<DriveItemEntity>> =
            allFiles.groupBy { it.virtualParentId ?: "0" }
        private val filesByChatId: Map<Long, List<DriveItemEntity>> =
            allFiles.groupBy { it.parentChatId }
        private val childrenByParent: Map<String, Set<String>> = buildMap<String, MutableSet<String>> {
            allFolders.forEach { folder ->
                if (folder.isVirtual && folder.virtualId != null) {
                    val pid = folder.virtualParentId ?: "0"
                    getOrPut(pid) { mutableSetOf() }.add(folder.virtualId)
                }
            }
            currentManifest.virtualFolders.values.forEach { vf ->
                val pid = vf.parentId.ifBlank { "0" }
                getOrPut(pid) { mutableSetOf() }.add(vf.id)
            }
        }
        private val virtualStatsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
        private val chatStatsCache = java.util.concurrent.ConcurrentHashMap<Long, Pair<Int, Long>>()

        override fun getVirtualStats(virtualId: String): Pair<Int, Long> {
            virtualStatsCache[virtualId]?.let { return it }
            val descendants = IterativeVirtualFolderTree.collectDescendantsBfs(virtualId, childrenByParent)
            var count = 0
            var total = 0L
            val seenGroups = mutableSetOf<String>()
            descendants.forEach { vid ->
                filesByVirtualParent[vid]?.forEach { file ->
                    count++
                    if (file.splitGroupId == null) {
                        total += file.size
                    } else if (seenGroups.add(file.parentChatId.toString() + "|" + file.splitGroupId)) {
                        total += logicalFileSize(file, splits)
                    }
                }
            }
            val res = count to total
            virtualStatsCache[virtualId] = res
            return res
        }

        override fun getPhysicalStats(chatId: Long): Pair<Int, Long> {
            chatStatsCache[chatId]?.let { return it }
            val files = filesByChatId[chatId].orEmpty()
            val res = files.size to computeLogicalSize(files, splits)
            chatStatsCache[chatId] = res
            return res
        }
    }

    private fun isFileContainerInActiveDrive(
        parentChatId: Long,
        virtualParentId: String?,
        allFoldersById: Map<Long, DriveItemEntity>,
        allVirtualFoldersById: Map<String, DriveItemEntity>
    ): Boolean {
        if (savedMessagesChatId != 0L && parentChatId == 0L) return false
        if (currentManifest.trashedFolderIds.containsKey(parentChatId.toString())) return false
        if (savedMessagesChatId != 0L && parentChatId != 0L && parentChatId != savedMessagesChatId) {
            val parentChannel = allFoldersById[parentChatId]
            if (parentChannel == null || parentChannel.isTrashed) return false
        } else if (parentChatId != 0L) {
            val parentChannel = allFoldersById[parentChatId]
            if (parentChannel != null && parentChannel.isTrashed) return false
        }
        val vPid = virtualParentId
        if (!vPid.isNullOrEmpty() && vPid != "0" && vPid != parentChatId.toString()) {
            if (isVirtualFolderOrAncestorTrashed(vPid) != null) return false
            var curParent: String = vPid
            var visited: MutableSet<String>? = null
            var depth = 0
            while (curParent.isNotEmpty() && curParent != "0" && depth < 1000) {
                if (depth > 0) {
                    val set = visited ?: HashSet<String>(4).also { set ->
                        set.add(vPid)
                        visited = set
                    }
                    if (!set.add(curParent)) break
                }
                if (curParent.startsWith("vf_")) {
                    if (currentManifest.deletedFolderIds.containsKey(curParent)) return false
                    if (currentManifest.trashedFolderIds.containsKey(curParent)) return false
                    val parentDb = allVirtualFoldersById[curParent]
                    if (parentDb != null && parentDb.isTrashed) return false
                    val parentManifest = currentManifest.virtualFolders[curParent]
                    if (parentManifest == null && parentDb == null) return false
                    curParent = parentManifest?.parentId ?: parentDb?.virtualParentId ?: "0"
                } else {
                    val chatId = curParent.toLongOrNull()
                    if (chatId != null && chatId != 0L && chatId != savedMessagesChatId) {
                        if (currentManifest.trashedFolderIds.containsKey(chatId.toString())) return false
                        val chFolder = allFoldersById[chatId]
                        if (chFolder != null && chFolder.isTrashed) return false
                    }
                    break
                }
                depth++
            }
        }
        return true
    }

    private fun resolveSplitLogicalSize(
        parentChatId: Long,
        splitGroupId: String,
        totalParts: Int,
        headSize: Long,
        splits: SplitGroupIndex
    ): Long {
        if (totalParts <= 1) return headSize
        return splits.info(
            chatId = parentChatId,
            groupId = splitGroupId,
            totalParts = totalParts,
            fallbackSize = headSize,
            masterSize = currentManifest.splitFileMasters[splitGroupId]?.totalSize,
            uploadingSize = _splitStatus.value[splitGroupId]?.totalSize
        ).size
    }

    private suspend fun loadSplitPartsPaged(
        dao: DriveDao = driveDao,
        includeTrashed: Boolean
    ): List<DriveDao.SplitPartStatRow> = CursorWindowSafeReader.readAllKeysetPaged(
        idOf = { it.id },
        chatIdOf = { it.parentChatId },
        fetchPage = { hasCursor, lastId, lastChatId, limit ->
            dao.getSplitPartsPage(includeTrashed, hasCursor, lastId, lastChatId, limit)
        }
    )

    private suspend fun loadActiveFilesPaged(dao: DriveDao = driveDao): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getActiveFilesPage(hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getActiveFilesSafeSingleRow(hasCursor, lastId, lastChatId)
            }
        )

    private suspend fun loadTrashedItemsPaged(dao: DriveDao = driveDao): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getTrashedItemsPage(hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getTrashedItemsSafeSingleRow(hasCursor, lastId, lastChatId)
            }
        )

    private suspend fun loadExpiredTrashedItemsPaged(dao: DriveDao, cutoff: Long): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getExpiredTrashedItemsPage(cutoff, hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getTrashedItemsSafeSingleRow(hasCursor, lastId, lastChatId)
                    ?.takeIf { it.trashedAt != null && it.trashedAt <= cutoff }
            }
        )

    private suspend fun loadVirtualFolderPaged(virtualParentId: String, dao: DriveDao = driveDao): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getItemsInVirtualFolderPage(virtualParentId, hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getItemsInVirtualFolderSafeSingleRow(virtualParentId, hasCursor, lastId, lastChatId)
            }
        ).sortedWith(
            compareByDescending<DriveItemEntity> { it.isFolder }
                .thenByDescending { it.createdAt }
                .thenByDescending { it.id }
        )

    private suspend fun loadChatRootPaged(parentChatId: Long, dao: DriveDao = driveDao): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getItemsInChatRootPage(parentChatId, hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getItemsInChatRootSafeSingleRow(parentChatId, hasCursor, lastId, lastChatId)
            }
        ).sortedWith(
            compareByDescending<DriveItemEntity> { it.isFolder }
                .thenByDescending { it.createdAt }
                .thenByDescending { it.id }
        )

    private suspend fun loadStarredItemsPaged(dao: DriveDao = driveDao): List<DriveItemEntity> =
        CursorWindowSafeReader.readAllKeysetPaged(
            idOf = { it.id },
            chatIdOf = { it.parentChatId },
            fetchPage = { hasCursor, lastId, lastChatId, limit ->
                dao.getStarredItemsPage(hasCursor, lastId, lastChatId, limit)
            },
            fetchSingleSafeRow = { hasCursor, lastId, lastChatId ->
                dao.getStarredItemsSafeSingleRow(hasCursor, lastId, lastChatId)
            }
        ).sortedWith(
            compareByDescending<DriveItemEntity> { it.isFolder }
                .thenByDescending { it.createdAt }
                .thenByDescending { it.id }
        )

    private fun mapEntityToDriveItem(
        entity: DriveItemEntity,
        allFiles: List<DriveItemEntity>,
        allFolders: List<DriveItemEntity>,
        statsIndex: FolderStatsLookup? = null
    ): DriveItem {
        return if (entity.isFolder) {
            val (itemCount, totalSize) = if (statsIndex != null) {
                if (entity.isVirtual) {
                    val vid = entity.virtualId
                    if (vid != null) statsIndex.getVirtualStats(vid) else (0 to 0L)
                } else {
                    statsIndex.getPhysicalStats(entity.id)
                }
            } else {
                val folderFiles = if (entity.isVirtual) {
                    val vid = entity.virtualId
                    if (vid != null) {
                        val descendantIds = collectDescendantVirtualIds(vid, allFolders)
                        allFiles.filter { (it.virtualParentId ?: "0") in descendantIds }
                    } else emptyList()
                } else {
                    allFiles.filter { it.parentChatId == entity.id }
                }
                folderFiles.size to computeLogicalSize(folderFiles)
            }
            val resolvedCreatedAt = if (entity.isVirtual) {
                val vfCreatedSec = entity.virtualId?.let { currentManifest.virtualFolders[it]?.createdAt } ?: 0L
                if (vfCreatedSec > 0L) vfCreatedSec * 1000L else entity.createdAt
            } else {
                entity.createdAt
            }
            DriveItem.Folder(
                id = entity.id,
                parentChatId = entity.parentChatId,
                name = entity.name,
                telegramChatId = entity.id,
                isStarred = entity.isStarred,
                isVirtual = entity.isVirtual,
                virtualId = entity.virtualId,
                virtualParentId = entity.virtualParentId,
                isSecure = entity.isSecure,
                createdAt = resolvedCreatedAt,
                itemCount = itemCount,
                totalSize = totalSize,
                colorHex = getResolvedFolderColor(entity.isVirtual, entity.virtualId, entity.id),
                isTrashed = entity.isTrashed,
                trashedAt = entity.trashedAt,
                isOffline = entity.isOffline
            )
        } else {
            val splits = statsIndex?.splits ?: latestSplitIndex
            val split = splitInfo(entity, splits)
            val size = split?.size ?: entity.size
            val validOfflinePath = if (entity.isOffline && !entity.offlinePath.isNullOrEmpty()) {
                // A big file counts as on the phone only as one joined copy, never as its first part.
                entity.offlinePath.takeIf { isOfflineFilePresentCached(it) && (split == null || File(it).length() == size) }
            } else null
            DriveItem.File(
                id = entity.id,
                parentChatId = entity.parentChatId,
                name = entity.name,
                size = size,
                mimeType = entity.mimeType,
                telegramFileId = entity.telegramFileId,
                thumbnailPath = entity.thumbnailPath,
                // A cached copy may have been removed by the cache limit (CacheJanitor): never show it as on the phone.
                localPath = validOfflinePath ?: entity.localPath?.takeIf { split == null && it.isNotEmpty() && isOfflineFilePresentCached(it) },
                isStarred = entity.isStarred,
                remoteUniqueId = entity.remoteUniqueId ?: "",
                splitGroupId = entity.splitGroupId,
                totalParts = entity.totalParts,
                virtualParentId = entity.virtualParentId,
                isEncrypted = entity.isEncrypted,
                createdAt = entity.createdAt,
                isTrashed = entity.isTrashed,
                trashedAt = entity.trashedAt,
                isOffline = entity.isOffline && validOfflinePath != null,
                offlinePath = validOfflinePath,
                splitUploadDone = entity.splitGroupId?.let { _splitStatus.value[it]?.done } ?: -1,
                splitInterrupted = entity.splitGroupId?.let { _splitStatus.value[it]?.let { st -> !st.running } } ?: false,
                splitIncomplete = split?.incomplete == true,
                splitPartsPresent = split?.partsPresent ?: 0
            )
        }
    }

    private fun deduplicateFolderEntities(folderEntities: List<DriveItemEntity>): List<DriveItemEntity> {
        val validVirtualIds = currentManifest.virtualFolders.keys
        val deletedIds = currentManifest.deletedFolderIds.keys
        val seenVirtualIds = mutableSetOf<String>()
        val seenPhysicalIds = mutableSetOf<Long>()

        // Sort so rows matching savedMessagesChatId (non-zero) are preferred over parentChatId == 0L
        val sorted = folderEntities.sortedByDescending { entity ->
            if (savedMessagesChatId != 0L && entity.parentChatId == savedMessagesChatId) 1 else 0
        }

        val result = mutableListOf<DriveItemEntity>()
        for (entity in sorted) {
            if (entity.isSecure) continue
            if (entity.isVirtual) {
                val vid = entity.virtualId ?: continue
                if (entity.name.startsWith("Recovered_")) continue
                if (vid in deletedIds) continue
                if (validVirtualIds.isNotEmpty() && vid !in validVirtualIds) continue
                if (seenVirtualIds.add(vid)) {
                    val manifestVf = currentManifest.virtualFolders[vid]
                    val resolvedParentVfId = if (
                        manifestVf != null &&
                        manifestVf.parentId.startsWith("vf_") &&
                        manifestVf.parentId !in deletedIds
                    ) {
                        manifestVf.parentId
                    } else {
                        entity.virtualParentId ?: "0"
                    }
                    result.add(
                        entity.copy(
                            name = manifestVf?.name ?: entity.name,
                            virtualParentId = resolvedParentVfId
                        )
                    )
                }
            } else {
                if (seenPhysicalIds.add(entity.id)) {
                    result.add(entity)
                }
            }
        }
        return result.sortedWith(compareByDescending<DriveItemEntity> { it.isVirtual }.thenBy { it.name.lowercase() })
    }

    private fun isOfflineFilePresentCached(path: String): Boolean {
        val now = System.currentTimeMillis()
        val cached = offlineFileExistsCache[path]
        if (cached != null && now - cached.first < 15_000L) {
            return cached.second
        }
        val exists = try {
            File(path).exists()
        } catch (_: Exception) {
            false
        }
        offlineFileExistsCache[path] = now to exists
        return exists
    }

    @OptIn(FlowPreview::class)
    fun getAllAvailableFolders(): Flow<List<DriveItem.Folder>> {
        return combine(
            foldersMetaFlow,
            folderStatsAggregateFlow,
            _folderColorVersion
        ) { meta, statsIndex, _ ->
            meta.uniqueAllFolders.mapNotNull { entity ->
                mapEntityToDriveItem(entity, emptyList(), meta.uniqueAllFolders, statsIndex) as? DriveItem.Folder
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    @OptIn(FlowPreview::class)
    fun getAllFiles(): Flow<List<DriveItem.File>> {
        return combine(
            driveDao.observeActiveFilesRevision().distinctUntilChanged(),
            foldersMetaFlow,
            _folderColorVersion
        ) { _, meta, _ -> meta }
            .debounce(80L)
            .map { meta ->
                val entities = loadActiveFilesPaged()
                    .sortedWith(
                        compareByDescending<DriveItemEntity> { it.createdAt }
                            .thenByDescending { it.id }
                    )
                val allFoldersById = meta.allFoldersById
                val allVirtualFoldersById = meta.allVirtualFoldersById
                val splits = buildSplitIndex(entities)
                entities
                    .filter { it.partIndex == 0 && isEntityInActiveDrive(it, allFoldersById, allVirtualFoldersById) }
                    .distinctBy { "${it.parentChatId}_${it.id}" }
                    .map { entity -> mapFileEntityFast(entity, splits) }
            }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("all_files mapping failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
    }

    @OptIn(FlowPreview::class)
    fun getDriveBinStats(): Flow<DriveBinStats> {
        return combine(
            driveDao.observeTrashedItemsRevision().distinctUntilChanged(),
            driveDao.observeActiveFilesRevision().distinctUntilChanged(),
            foldersMetaFlow,
            _folderColorVersion
        ) { _, _, meta, _ -> meta }
            .coalesceAfterFirst { 150L }
            .map { meta ->
                val allNonSplitAggs = driveDao.getAllNonSplitFolderAggregates()
                val activeNonSplitAggs = driveDao.getActiveNonSplitFolderAggregates()
                val allSplitRows = loadSplitPartsPaged(includeTrashed = true)
                val splits = AggregateFolderStatsIndex.buildSplitIndexFromRows(allSplitRows)
                DriveBinStatsComputer.compute(
                    allNonSplitAggs = allNonSplitAggs,
                    activeNonSplitAggs = activeNonSplitAggs,
                    allSplitRows = allSplitRows,
                    savedMessagesChatId = savedMessagesChatId,
                    containerClassifier = { parentChatId, virtualParentId ->
                        classifyFileContainer(
                            parentChatId = parentChatId,
                            virtualParentId = virtualParentId,
                            allFoldersById = meta.allFoldersById,
                            allVirtualFoldersById = meta.allVirtualFoldersById
                        )
                    },
                    isSplitManifestTrashed = { row ->
                        currentManifest.trashedFileIds.containsKey("${row.parentChatId}_${row.id}") ||
                            (row.parentChatId == savedMessagesChatId && currentManifest.trashedFileIds.containsKey("0_${row.id}"))
                    },
                    splitSizeResolver = { head ->
                        resolveSplitLogicalSize(head.parentChatId, head.splitGroupId, head.totalParts, head.size, splits)
                    }
                )
            }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("drive_bin_stats failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
    }

    @OptIn(FlowPreview::class)
    fun getStarredItems(): Flow<List<DriveItem>> {
        return combine(
            driveDao.observeStarredRevision().distinctUntilChanged(),
            foldersMetaFlow,
            folderStatsAggregateFlow,
            _folderColorVersion
        ) { _, meta, statsIndex, _ -> meta to statsIndex }
            .conflate()
            .map { (meta, statsIndex) ->
                val entities = loadStarredItemsPaged()
                entities
                    .filter { (it.isFolder || it.partIndex == 0) && isEntityInActiveDrive(it, meta.allFoldersById, meta.allVirtualFoldersById) }
                    .distinctBy { if (it.isFolder && it.isVirtual) "vf_${it.virtualId}" else "${it.parentChatId}_${it.id}" }
                    .map { entity ->
                        if (entity.isFolder) {
                            mapEntityToDriveItem(entity, emptyList(), meta.uniqueAllFolders, statsIndex)
                        } else {
                            mapFileEntityFast(entity, statsIndex.splits)
                        }
                    }
            }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("starred mapping failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
    }

    @OptIn(FlowPreview::class)
    fun getTrashedItemsFlow(): Flow<List<DriveItem>> {
        return combine(
            driveDao.observeTrashedItemsRevision().distinctUntilChanged(),
            driveDao.getAllFoldersIncludingTrashedFlow(),
            _folderColorVersion
        ) { _, allFolders, _ -> allFolders }
            .conflate()
            .map { allFolders ->
                val entities = loadTrashedItemsPaged()
                    .sortedWith(
                        compareByDescending<DriveItemEntity> { it.trashedAt ?: 0L }
                            .thenByDescending { it.id }
                    )
                val hasFoldersInTrash = entities.any { it.isFolder }
                val splitRows = loadSplitPartsPaged(includeTrashed = true)
                val splits = AggregateFolderStatsIndex.buildSplitIndexFromRows(splitRows)
                val statsIndex: FolderStatsLookup? = if (hasFoldersInTrash) {
                    val nonSplitAggs = driveDao.getAllNonSplitFolderAggregates()
                    val manifestParents = synchronized(manifestLock) {
                        currentManifest.virtualFolders.mapValues { it.value.parentId }
                    }
                    AggregateFolderStatsIndex(
                        nonSplitAggs = nonSplitAggs,
                        splitRows = splitRows,
                        allFolders = allFolders,
                        manifestVirtualFolderParents = manifestParents,
                        splits = splits,
                        splitSizeResolver = { chatId, gid, totalParts, headSize ->
                            resolveSplitLogicalSize(chatId, gid, totalParts, headSize, splits)
                        }
                    )
                } else {
                    null
                }
                entities
                    .filter { entity ->
                        if (entity.isFolder) {
                            if (entity.isVirtual) {
                                val vid = entity.virtualId ?: return@filter false
                                !entity.name.startsWith("Recovered_") && !currentManifest.deletedFolderIds.containsKey(vid)
                            } else {
                                !(savedMessagesChatId != 0L && entity.parentChatId == 0L && entity.id == 0L)
                            }
                        } else {
                            entity.partIndex == 0 && !(savedMessagesChatId != 0L && entity.parentChatId == 0L)
                        }
                    }
                    .distinctBy { if (it.isFolder && it.isVirtual) "vf_${it.virtualId}" else "${it.parentChatId}_${it.id}" }
                    .map { entity ->
                        if (entity.isFolder) {
                            mapEntityToDriveItem(entity, emptyList(), allFolders, statsIndex)
                        } else {
                            mapFileEntityFast(entity, splits)
                        }
                    }
            }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("trash mapping failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
    }

    fun getOfflineItemsFlow(
        folderId: Long? = null,
        virtualParentId: String = "0",
        searchQuery: String = ""
    ): Flow<List<DriveItem>> {
        return combine(
            driveDao.getOfflineItemsFlow(),
            foldersMetaFlow,
            folderStatsAggregateFlow,
            _folderColorVersion
        ) { offlineEntities, meta, statsIndex, _ ->
            val validOfflineFiles = offlineEntities.filter { entity ->
                if (entity.isFolder || entity.partIndex != 0) return@filter false
                if (!isEntityInActiveDrive(entity, meta.allFoldersById, meta.allVirtualFoldersById)) return@filter false
                if (!entity.isOffline || entity.offlinePath.isNullOrEmpty()) return@filter false
                val split = splitInfo(entity, statsIndex.splits)
                val expectedSize = split?.size ?: entity.size
                isOfflineFilePresentCached(entity.offlinePath) && (split == null || File(entity.offlinePath).length() == expectedSize)
            }.distinctBy { "${it.parentChatId}_${it.id}" }
            val offlineFoldersAll = meta.uniqueAllFolders.filter { it.isOffline }
            val offlineStatsIndex = FolderStatsIndex(validOfflineFiles, offlineFoldersAll, statsIndex.splits)
            val (visibleFolders, visibleFiles) = OfflineHierarchyHelper.visibleOfflineEntities(
                allActiveFolders = meta.uniqueAllFolders,
                validOfflineFiles = validOfflineFiles,
                currentFolderId = folderId,
                currentVirtualFolderId = virtualParentId,
                savedMessagesChatId = savedMessagesChatId,
                searchQuery = searchQuery
            )
            val mappedFolders = visibleFolders.map { entity ->
                mapEntityToDriveItem(entity, validOfflineFiles, offlineFoldersAll, offlineStatsIndex)
            }
            val mappedFiles = visibleFiles.map { entity ->
                mapEntityToDriveItem(entity, validOfflineFiles, offlineFoldersAll, offlineStatsIndex)
            }
            mappedFolders + mappedFiles
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    fun getRecentFilesFlow(): Flow<List<DriveItem.File>> {
        val cutoff = System.currentTimeMillis() - RECENT_WINDOW_MS
        return combine(
            driveDao.getRecentFilesFlow(cutoff),
            driveDao.getAllFoldersIncludingTrashedFlow(),
            _folderColorVersion
        ) { entities, allFolders, _ ->
            val allFoldersById = allFolders.filter { !it.isVirtual }.associateBy { it.id }
            val allVirtualFoldersById = allFolders.filter { it.isVirtual && it.virtualId != null }
                .associateBy { it.virtualId!! }
            entities
                .filter { it.partIndex == 0 && isEntityInActiveDrive(it, allFoldersById, allVirtualFoldersById) }
                .distinctBy { "${it.parentChatId}_${it.id}" }
                .mapNotNull { entity ->
                    mapEntityToDriveItem(entity, emptyList(), emptyList()) as? DriveItem.File
                }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    private class FoldersMetaSnapshot(
        val allFoldersById: Map<Long, DriveItemEntity>,
        val allVirtualFoldersById: Map<String, DriveItemEntity>,
        val uniqueAllFolders: List<DriveItemEntity>
    )

    /**
     * Lightweight folder-only index (~56 rows instead of entire file table) keyed on
     * [_folderStructureVersion] so 1-file trash/restore/star mutations do NOT re-trigger
     * folder hierarchy rebuilds or wide queries.
     */
    @OptIn(FlowPreview::class)
    private val foldersMetaFlow: Flow<FoldersMetaSnapshot> by lazy {
        combine(
            driveDao.getAllFoldersIncludingTrashedFlow(),
            _folderStructureVersion
        ) { folders, _ -> folders }
            .map { allFolders ->
                val allFoldersById = allFolders.filter { !it.isVirtual }.associateBy { it.id }
                val allVirtualFoldersById = allFolders.filter { it.isVirtual && it.virtualId != null }
                    .associateBy { it.virtualId!! }
                val activeFolders = allFolders.filter { isEntityInActiveDrive(it, allFoldersById, allVirtualFoldersById) }
                val uniqueAllFolders = deduplicateFolderEntities(activeFolders)
                FoldersMetaSnapshot(allFoldersById, allVirtualFoldersById, uniqueAllFolders)
            }
            .flowOn(Dispatchers.Default)
            .shareIn(scope, SharingStarted.WhileSubscribed(120_000), replay = 1)
    }

    /** Emits the very first value immediately (0ms folder open/back), then coalesces bursts during active jobs. */
    private fun <T> Flow<T>.coalesceAfterFirst(windowMsProvider: () -> Long): Flow<T> = kotlinx.coroutines.flow.flow {
        var first = true
        var lastEmitAt = 0L
        collect { value ->
            val now = android.os.SystemClock.elapsedRealtime()
            val window = windowMsProvider()
            if (first || window <= 0L || now - lastEmitAt >= window) {
                first = false
                lastEmitAt = now
                emit(value)
            } else {
                kotlinx.coroutines.delay((window - (now - lastEmitAt)).coerceAtMost(window))
                lastEmitAt = android.os.SystemClock.elapsedRealtime()
                emit(value)
            }
        }
    }

    private suspend fun computeAggregateFolderStatsSnapshot(
        meta: FoldersMetaSnapshot,
        slot: String
    ): SlotLiveFolderStats {
        val cleanSlot = slot.ifBlank { "default" }
        val rawAggs = driveDao.getActiveNonSplitFolderAggregates()
        val activeAggs = rawAggs.filter { row ->
            isFileContainerInActiveDrive(
                row.parentChatId,
                row.virtualParentId,
                meta.allFoldersById,
                meta.allVirtualFoldersById
            )
        }
        val rawSplits = loadSplitPartsPaged(includeTrashed = false)
        val activeSplits = rawSplits.filter { row ->
            !row.isTrashed &&
                !currentManifest.trashedFileIds.containsKey("${row.parentChatId}_${row.id}") &&
                !(row.parentChatId == savedMessagesChatId && currentManifest.trashedFileIds.containsKey("0_${row.id}")) &&
                isFileContainerInActiveDrive(
                    row.parentChatId,
                    row.virtualParentId,
                    meta.allFoldersById,
                    meta.allVirtualFoldersById
                )
        }
        val splits = AggregateFolderStatsIndex.buildSplitIndexFromRows(activeSplits)
        latestSplitIndex = splits
        val manifestParents = synchronized(manifestLock) {
            currentManifest.virtualFolders.mapValues { it.value.parentId }
        }
        val stats = AggregateFolderStatsIndex(
            nonSplitAggs = activeAggs,
            splitRows = activeSplits,
            allFolders = meta.uniqueAllFolders,
            manifestVirtualFolderParents = manifestParents,
            splits = splits,
            splitSizeResolver = { chatId, gid, totalParts, headSize ->
                resolveSplitLogicalSize(chatId, gid, totalParts, headSize, splits)
            }
        )
        val slotSnapshot = SlotLiveFolderStats(cleanSlot, stats)
        if (activeSlot() == cleanSlot) {
            latestFolderStatsIndex = stats
            latestLiveFolderStats = slotSnapshot
            schedulePersistFolderStatsCache(cleanSlot, meta.uniqueAllFolders, stats)
        }
        return slotSnapshot
    }

    /**
     * CursorWindow-safe folder statistics index built exclusively from SQL `GROUP BY` aggregates
     * (~60 tiny rows) + narrow split-part rows. Emits immediately on cold start (0ms first-emit
     * delay via [coalesceAfterFirst]) and coalesces bursts during active Move/Copy jobs.
     */
    @OptIn(FlowPreview::class)
    private val slotFolderStatsFlow: Flow<SlotLiveFolderStats> by lazy {
        combine(
            driveDao.observeActiveFilesRevision().distinctUntilChanged(),
            foldersMetaFlow
        ) { _, meta -> meta }
            .conflate()
            .coalesceAfterFirst { if (activeMoveCopyJobs.isEmpty()) 150L else 1_200L }
            .map { meta ->
                computeAggregateFolderStatsSnapshot(meta, activeSlot())
            }
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("folder_stats failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                Log.e("DriveRepo", "Aggregate stats mapping failed (attempt=${attempt + 1})", error)
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
            .shareIn(scope, SharingStarted.WhileSubscribed(120_000), replay = 1)
    }

    private val folderStatsAggregateFlow: Flow<AggregateFolderStatsIndex> by lazy {
        slotFolderStatsFlow.map { it.index }
    }

    private data class FilteredFolderView(
        val meta: FoldersMetaSnapshot,
        val filtered: List<DriveItemEntity>,
        val visibleFolders: List<DriveItemEntity>,
        val localSplitIndex: SplitGroupIndex
    )

    @OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun getItems(chatId: Long?, virtualParentId: String = "0", searchQuery: String = ""): Flow<List<DriveItem>> {
        val targetChatId = chatId ?: savedMessagesChatId
        val isVirtualView = virtualParentId.isNotEmpty() && virtualParentId != "0"
        val folderQueryFlow: Flow<List<DriveItemEntity>> = when {
            searchQuery.isNotEmpty() -> driveDao.searchGlobal(searchQuery)
                .conflate()
                .coalesceAfterFirst { if (activeMoveCopyJobs.isEmpty()) 0L else 280L }
            isVirtualView -> driveDao.observeVirtualFolderRevision(virtualParentId)
                .distinctUntilChanged()
                .conflate()
                .coalesceAfterFirst { if (activeMoveCopyJobs.isEmpty()) 0L else 280L }
                .map { loadVirtualFolderPaged(virtualParentId) }
            targetChatId != 0L -> driveDao.observeChatRootRevision(targetChatId)
                .distinctUntilChanged()
                .conflate()
                .coalesceAfterFirst { if (activeMoveCopyJobs.isEmpty()) 0L else 280L }
                .map { loadChatRootPaged(targetChatId) }
            else -> kotlinx.coroutines.flow.flowOf(emptyList())
        }

        val baseViewFlow: Flow<FilteredFolderView> = combine(
            folderQueryFlow,
            foldersMetaFlow,
            _folderColorVersion
        ) { entities, meta, _ ->
            val allFoldersById = meta.allFoldersById
            val allVirtualFoldersById = meta.allVirtualFoldersById
            val hasSplitInFolder = entities.any { !it.isFolder && it.splitGroupId != null }
            val localSplitIndex = if (hasSplitInFolder) buildSplitIndex(entities) else latestSplitIndex
            val seenVirtualIds = HashSet<String>()
            val seenPhysicalFolderIds = HashSet<Long>()
            val filtered = ArrayList<DriveItemEntity>(entities.size)
            val visibleFolders = ArrayList<DriveItemEntity>()
            for (entity in entities) {
                if (!isEntityInActiveDrive(entity, allFoldersById, allVirtualFoldersById)) continue
                if (entity.isVirtual && entity.name.startsWith("Recovered_")) continue
                if (entity.isFolder) {
                    if (entity.isVirtual) {
                        val vid = entity.virtualId ?: continue
                        if (currentManifest.deletedFolderIds.containsKey(vid)) continue
                        if (currentManifest.virtualFolders.isNotEmpty() && !currentManifest.virtualFolders.containsKey(vid)) continue
                        if (!seenVirtualIds.add(vid)) continue
                    } else {
                        if (!seenPhysicalFolderIds.add(entity.id)) continue
                    }
                    filtered.add(entity)
                    visibleFolders.add(entity)
                } else if (entity.partIndex == 0) {
                    filtered.add(entity)
                }
            }
            FilteredFolderView(
                meta = meta,
                filtered = filtered,
                visibleFolders = visibleFolders,
                localSplitIndex = localSplitIndex
            )
        }

        return baseViewFlow.flatMapLatest { view ->
            if (view.visibleFolders.isEmpty()) {
                val mappedFiles = ArrayList<DriveItem>(view.filtered.size)
                for (entity in view.filtered) {
                    mappedFiles.add(mapFileEntityFast(entity, view.localSplitIndex))
                }
                kotlinx.coroutines.flow.flowOf(uniqueDriveItems(mappedFiles))
            } else {
                slotFolderStatsFlow
                    .map<SlotLiveFolderStats, SlotLiveFolderStats?> { it }
                    .onStart { emit(latestLiveFolderStats) }
                    .map { emittedSlotStats ->
                        val currentSlot = activeSlot()
                        val effectiveLive = emittedSlotStats?.takeIf { it.slot == currentSlot }
                            ?: latestLiveFolderStats?.takeIf { it.slot == currentSlot }
                        val resolvedStats = FolderStatsFirstFrameResolver.resolve(
                            activeSlot = currentSlot,
                            liveSlot = effectiveLive?.slot,
                            liveIndex = effectiveLive?.index,
                            cachedLookup = getCachedFolderStatsForSlot(currentSlot),
                            visibleFolders = view.visibleFolders,
                            computeInlineLive = {
                                computeAggregateFolderStatsSnapshot(view.meta, currentSlot).index
                            }
                        )
                        val mapped = ArrayList<DriveItem>(view.filtered.size)
                        for (entity in view.filtered) {
                            if (entity.isFolder) {
                                mapped.add(mapEntityToDriveItem(entity, emptyList(), view.meta.uniqueAllFolders, resolvedStats))
                            } else {
                                mapped.add(mapFileEntityFast(entity, view.localSplitIndex))
                            }
                        }
                        uniqueDriveItems(mapped)
                    }
            }
        }.distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("items mapping failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                Log.e("DriveRepo", "Retrying item mapping (attempt=${attempt + 1})", error)
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }.flowOn(Dispatchers.Default)
    }

    /** Fast file entity mapper using the folder's split index without scanning whole-drive lists. */
    private fun mapFileEntityFast(entity: DriveItemEntity, splits: SplitGroupIndex): DriveItem.File {
        val split = splitInfo(entity, splits)
        val size = split?.size ?: entity.size
        val validOfflinePath = if (entity.isOffline && !entity.offlinePath.isNullOrEmpty()) {
            entity.offlinePath.takeIf { isOfflineFilePresentCached(it) && (split == null || File(it).length() == size) }
        } else null
        return DriveItem.File(
            id = entity.id,
            parentChatId = entity.parentChatId,
            name = entity.name,
            size = size,
            mimeType = entity.mimeType,
            telegramFileId = entity.telegramFileId,
            thumbnailPath = entity.thumbnailPath,
            localPath = validOfflinePath ?: entity.localPath?.takeIf { split == null && it.isNotEmpty() && isOfflineFilePresentCached(it) },
            isStarred = entity.isStarred,
            remoteUniqueId = entity.remoteUniqueId ?: "",
            splitGroupId = entity.splitGroupId,
            totalParts = entity.totalParts,
            virtualParentId = entity.virtualParentId,
            isEncrypted = entity.isEncrypted,
            createdAt = entity.createdAt,
            isTrashed = entity.isTrashed,
            trashedAt = entity.trashedAt,
            isOffline = entity.isOffline && validOfflinePath != null,
            offlinePath = validOfflinePath,
            splitUploadDone = entity.splitGroupId?.let { _splitStatus.value[it]?.done } ?: -1,
            splitInterrupted = entity.splitGroupId?.let { _splitStatus.value[it]?.let { st -> !st.running } } ?: false,
            splitIncomplete = split?.incomplete == true,
            splitPartsPresent = split?.partsPresent ?: 0
        )
    }

    fun fetchFiles(chatId: Long? = null, forceRefresh: Boolean = false) {
        val currentSlot = activeSlot()
        val effectiveForce = forceRefresh || accountDatabaseManager.consumeNeedsFreshDriveSync()
        if (effectiveForce || recoveredFoldersCleanedSlot != currentSlot) {
            recoveredFoldersCleanedSlot = currentSlot
            scope.launch { cleanupRecoveredFoldersInDb() }
        }
        val targetChatId = chatId ?: savedMessagesChatId
        if (targetChatId == 0L) {
            val slot = currentSlot
            telegramClient.sendToSlot(slot, TdApi.GetMe()) { result ->
                if (result is TdApi.User && activeSlot() == slot) {
                    savedMessagesChatId = result.id
                    _savedMessagesChatIdFlow.value = result.id
                    manifestPrefs.edit().putLong("saved_messages_chat_id", result.id).apply()
                    scope.launch(manifestDiskDispatcher) {
                        com.awd.teledrive.data.local.ManifestFileStore.pruneLegacyZeroKeys(manifestPrefs, result.id)
                    }
                    val now = System.currentTimeMillis()
                    lastFullSyncTimeMs = now
                    lastChatFetchTimeMs[savedMessagesChatId] = now
                    fetchCloudManifest { syncFolders { loadAllDriveItems(savedMessagesChatId) } }
                } else if (activeSlot() == slot && savedMessagesChatId == 0L) {
                    verificationDetail.value = "Saved Messages unavailable"
                    scheduleManifestRetry(slot, 0L) {}
                }
            }
        } else {
            val now = System.currentTimeMillis()
            val lastChatFetch = lastChatFetchTimeMs[targetChatId] ?: 0L
            val lastFullSync = lastFullSyncTimeMs
            if (!effectiveForce && now - lastChatFetch < 45_000L && now - lastFullSync < 60_000L) {
                // Already synced recently; local Room cache serves the folder instantaneously without redundant network/chat scans
                return
            }
            lastChatFetchTimeMs[targetChatId] = now
            if (VerificationPolicy.fresh(cloudManifestLoaded, verifiedElapsed, android.os.SystemClock.elapsedRealtime())) {
                loadAllDriveItems(targetChatId)
            } else if (effectiveForce || !cloudManifestLoaded || now - lastFullSync >= 60_000L) {
                lastFullSyncTimeMs = now
                fetchCloudManifest { syncFolders { loadAllDriveItems(targetChatId) } }
            } else {
                loadAllDriveItems(targetChatId)
            }
        }
    }

    private fun syncFolders(onComplete: () -> Unit = {}) {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        scope.launch {
            val chatLists = listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())
            // Load chats into TDLib's chat list first so fresh installs never miss channel folders.
            chatLists.forEach { chatList ->
                withTimeoutOrNull(15_000L) { sendForAccount(slot, TdApi.LoadChats(chatList, 1000)) }
            }
            var listsProcessed = 0
            val finishLock = Any()
            fun markListDone() {
                val allDone = synchronized(finishLock) {
                    listsProcessed++
                    listsProcessed == chatLists.size
                }
                if (allDone) onComplete()
            }
            chatLists.forEach { chatList ->
                telegramClient.sendToSlot(slot, TdApi.GetChats(chatList, 5000)) { result ->
                    if (result is TdApi.Chats) {
                        if (result.chatIds.isEmpty()) {
                            markListDone()
                            return@sendToSlot
                        }
                        val remaining = java.util.concurrent.atomic.AtomicInteger(result.chatIds.size)
                        result.chatIds.forEach { cid ->
                            telegramClient.sendToSlot(slot, TdApi.GetChat(cid)) { chatResult ->
                                if (chatResult is TdApi.Chat) processDiscoveredFolder(chatResult)
                                if (remaining.decrementAndGet() == 0) markListDone()
                            }
                        }
                    } else {
                        markListDone()
                    }
                }
            }
        }
    }

    private fun loadAllDriveItems(chatId: Long) {
        fetchHistoryRecursively(chatId, 0, mutableListOf(), java.util.concurrent.atomic.AtomicInteger(0))
    }

    /**
     * Reads a chat's whole history page by page. A page that fails is asked again (4 times, longer
     * pauses); if it still fails the read stops WITHOUT removing anything, because the rest of the
     * history was simply not read.
     */
    private fun fetchHistoryRecursively(
        chatId: Long,
        fromMessageId: Long,
        allFetchedIds: MutableList<Long>,
        seenMessages: java.util.concurrent.atomic.AtomicInteger,
        attempt: Int = 0,
        paginationGuard: HistoryPaginationGuard = HistoryPaginationGuard()
    ) {
        telegramClient.send(TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)) { result ->
            if (result !is TdApi.Messages) {
                if (attempt < 4) {
                    scope.launch {
                        kotlinx.coroutines.delay(1_500L * (attempt + 1))
                        fetchHistoryRecursively(chatId, fromMessageId, allFetchedIds, seenMessages, attempt + 1, paginationGuard)
                    }
                } else {
                    Log.w("DriveRepo", "History read of $chatId stopped: ${(result as? TdApi.Error)?.message}")
                    scope.launch { reconcileTrashStatesInDb() }
                }
                return@send
            }
            val batchMessages = result.messages
            if (batchMessages.isEmpty()) {
                scope.launch {
                    // Also when a chat holds only non-TeleNest files: their old rows must go.
                    if (allFetchedIds.isNotEmpty() || seenMessages.get() > 0) {
                        val now = System.currentTimeMillis()
                        recentlyCreatedMessageIds.entries.removeIf { now - it.value > 600_000L }
                        val keepIds = (
                            allFetchedIds +
                                recentlyCreatedMessageIds.keys.filter { it.first == chatId }.map { it.second } +
                                pendingSendMetaMap.keys.filter { it.slot == activeSlot() && it.chatId == chatId }.map { it.messageId }
                            ).distinct()
                        driveDao.deleteFilesByChatNotInList(chatId, keepIds)
                    } else {
                        // #24: First page came back empty. Confirm via GetChat that the chat is genuinely
                        // empty (readable chat with lastMessage == null) before clearing stale file rows.
                        val chatObj = withTimeoutOrNull(15_000L) { sendTdSuspend(TdApi.GetChat(chatId)) }
                        if (chatObj is TdApi.Chat && chatObj.lastMessage == null) {
                            driveDao.deleteFilesByChatNotInList(chatId, emptyList())
                        }
                    }
                    reconcileTrashStatesInDb()
                    onChatHistoryComplete(chatId)
                }
                return@send
            }

            scope.launch(Dispatchers.Default) {
                seenMessages.addAndGet(batchMessages.size)
                batchMessages.forEach { message ->
                    if (message.sendingState != null) {
                        allFetchedIds.add(message.id)
                    }
                }

                val entities = batchMessages.mapNotNull { message ->
                    if (message.sendingState != null) return@mapNotNull null
                    mapMessageToEntity(chatId, message)
                }

                allFetchedIds.addAll(entities.map { it.id })
                driveDao.insertItemsPreservingStarred(entities)

                // #29: No arbitrary 200k cap — paginate until Telegram runs out or loop guard trips.
                when (val step = paginationGuard.nextStep(batchMessages.lastOrNull()?.id)) {
                    is HistoryPaginationGuard.Step.Continue -> {
                        fetchHistoryRecursively(chatId, step.nextFromId, allFetchedIds, seenMessages, 0, paginationGuard)
                    }
                    HistoryPaginationGuard.Step.Stop -> {
                        Log.w("DriveRepo", "History pagination stopped by loop guard for chat $chatId")
                        reconcileTrashStatesInDb()
                        onChatHistoryComplete(chatId)
                    }
                }
            }
        }
    }

    /**
     * After Saved Messages (which holds every virtual folder's data) was read to its end with the
     * cloud manifest loaded, every folder is known. Files read before their folder was seen are
     * placed again with one more (local, fast) read of each Drive chat.
     */
    private fun onChatHistoryComplete(chatId: Long) {
        if (chatId != savedMessagesChatId || savedMessagesChatId == 0L) return
        savedMessagesHistoryComplete = true
        if (!cloudManifestLoaded || driveStructureComplete) return
        driveStructureComplete = true
        scope.launch {
            syncVirtualFoldersToDb(immediate = true)
            reconcileTrashStatesInDb()
            // Avoid redundant second full rescan when VFOLDER metadata was already prefetched before history started.
            if (!vfolderPrefetchComplete) {
                loadAllDriveItems(savedMessagesChatId)
            }
            val chats = driveDao.getAllItemsSync()
                .filter { it.isFolder && !it.isVirtual && it.id != savedMessagesChatId }
                .map { it.id }
                .toSet() + currentManifest.secureFolderChatIds
            chats.filter { preloadedChannelIds.add(it) }.forEach { loadAllDriveItems(it) }
        }
    }

    /**
     * Gallery Backup items live in their own channel and database. They must never become Drive
     * rows (Home, search, filters, starred, trash, manifest), whichever Drive path reads them.
     */
    private fun isGalleryBackupMessage(chatId: Long, message: TdApi.Message): Boolean {
        val galleryChatId = gallerySettingsStore.active.value.galleryChatId
        if (galleryChatId != 0L && chatId == galleryChatId) return true
        val caption = when (val c = message.content) {
            is TdApi.MessageDocument -> c.caption?.text
            is TdApi.MessagePhoto -> c.caption?.text
            is TdApi.MessageVideo -> c.caption?.text
            is TdApi.MessageAnimation -> c.caption?.text
            is TdApi.MessageAudio -> c.caption?.text
            else -> null
        }
        return com.awd.teledrive.gallery.GalleryTag.containsTag(caption) && com.awd.teledrive.gallery.GalleryTag.parse(caption) != null
    }

    /** Vault files, folders and the key file live in Saved Messages too; the Drive must never list them. */
    private fun isVaultMessage(message: TdApi.Message): Boolean {
        val caption = (message.content as? TdApi.MessageDocument)?.caption?.text
        return com.awd.teledrive.vault.VaultTag.isVaultText(caption)
    }

    private fun mapMessageToEntity(chatId: Long, message: TdApi.Message): DriveItemEntity? {
        if (isGalleryBackupMessage(chatId, message)) return null
        if (isVaultMessage(message)) return null
        if (isManifestFileMessage(message)) {
            if (chatId == savedMessagesChatId && message.sendingState == null &&
                message.id !in readPrimaryManifestFileIds &&
                pendingDiscoveredManifestFileIds.add(message.id)
            ) {
                mergeDiscoveredManifestFileAsync(message)
            }
            return null
        }
        // The Gallery's trash/favourites state file (Saved Messages) is not a Drive file.
        if (com.awd.teledrive.gallery.GalleryCloudState.isStateMessage(message)) return null
        // The account's Drive key document (Saved Messages) is not a Drive file.
        if (com.awd.teledrive.data.secure.DriveKeyRing.isKeyMessage(message)) return null
        val isSecureFolder = currentManifest.secureFolderChatIds.contains(chatId)
        val content = message.content
        
        // Handle Distributed Metadata Text Messages
        if (content is TdApi.MessageText && chatId == savedMessagesChatId) {
            val text = content.text.text
            if (text.startsWith(MANIFEST_PREFIX) && !text.startsWith(MANIFEST_BACKUP_PREFIX)) {
                try {
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        val m = json.decodeFromString<TeleDriveManifest>(text.substring(jsonStartIndex).trim())
                        val ignoreStaleLegacyText = m.stateVersion < 2 &&
                            currentManifest.stateVersion >= 2 &&
                            readPrimaryManifestFileIds.isNotEmpty()
                        if (!ignoreStaleLegacyText) {
                            synchronized(manifestLock) {
                                if (readPrimaryManifestFileIds.isEmpty() && (manifestMessageId == 0L || message.id > manifestMessageId)) {
                                    manifestMessageId = message.id
                                }
                                currentManifest = mergeManifests(currentManifest, m)
                            }
                            scheduleSaveLocalManifest()
                            syncVirtualFoldersToDb()
                        }
                    }
                } catch (e: Exception) { }
            } else if (text.startsWith(VFOLDER_META_PREFIX)) {
                // Never resurrect virtual folders from history before cloud manifest is verified on a fresh install.
                if (!cloudManifestLoaded) return null
                try {
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        val vf = json.decodeFromString<VirtualFolder>(text.substring(jsonStartIndex))
                        if (vf.name.startsWith("Recovered_")) {
                            synchronized(manifestLock) {
                                val updatedDel = currentManifest.deletedFolderIds.toMutableMap()
                                updatedDel[vf.id] = System.currentTimeMillis() / 1000
                                currentManifest = sanitizeManifest(currentManifest.copy(deletedFolderIds = updatedDel))
                            }
                            scheduleSaveLocalManifest()
                            telegramClient.send(TdApi.DeleteMessages(savedMessagesChatId, longArrayOf(message.id), true)) {}
                            return null
                        }
                        
                        // Check if this folder was deleted
                        val deletedAt = currentManifest.deletedFolderIds[vf.id]
                        if (deletedAt != null && vf.createdAt <= deletedAt) {
                            // Skip re-adding deleted folder
                            return null
                        }

                        var folderChanged = false
                        synchronized(manifestLock) {
                            val existing = currentManifest.virtualFolders[vf.id]
                            val vfEffectiveTime = maxOf(vf.updatedAt, vf.createdAt)
                            val existingEffectiveTime = if (existing != null) maxOf(existing.updatedAt, existing.createdAt) else -1L
                            val needFolderUpdate = existing == null || vfEffectiveTime > existingEffectiveTime
                            val needMetaIdUpdate = currentManifest.folderMetadataIds[vf.id] != message.id
                            if (needFolderUpdate || needMetaIdUpdate) {
                                val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                                val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                                if (needFolderUpdate) updatedFolders[vf.id] = vf
                                updatedMetaIds[vf.id] = message.id
                                currentManifest = sanitizeManifest(
                                    applyLocalRenames(
                                        currentManifest.copy(
                                            virtualFolders = updatedFolders,
                                            folderMetadataIds = updatedMetaIds
                                        )
                                    )
                                )
                                folderChanged = true
                            }
                        }
                        if (folderChanged) {
                            scheduleSaveLocalManifest()
                            syncVirtualFoldersToDb()
                        }
                    }
                } catch (e: Exception) { }
            } else if (text.startsWith(FILE_META_PREFIX)) {
                try {
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        val jsonStr = text.substring(jsonStartIndex)
                        if (jsonStr.contains("partMessageIds")) {
                            // It's a SplitFileMaster
                            val master = json.decodeFromString<SplitFileMaster>(jsonStr)
                            var changed = false
                            synchronized(manifestLock) {
                                val incoming = master.copy(metadataMessageId = message.id)
                                if (currentManifest.splitFileMasters[master.groupId] != incoming) {
                                    val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
                                    updatedMasters[master.groupId] = incoming
                                    currentManifest = currentManifest.copy(splitFileMasters = updatedMasters)
                                    changed = true
                                }
                            }
                            if (changed) scheduleSaveLocalManifest()
                        } else {
                            // It's a regular FileMetadata
                            val meta = json.decodeFromString<FileMetadata>(jsonStr)
                            val pendingOverride = if (savedMessagesChatId != 0L) {
                                pendingSendMetaMap[SendKey(activeSlot(), savedMessagesChatId, meta.messageId)]
                            } else null
                            val effectiveVfId = pendingOverride?.virtualFolderId ?: meta.virtualFolderId ?: "0"
                            var shouldApplyMeta = false
                            synchronized(manifestLock) {
                                val existingMetaMsgId = currentManifest.fileMetadataIds[meta.messageId.toString()] ?: 0L
                                if (message.id >= existingMetaMsgId) {
                                    val updatedMappings = currentManifest.fileMappings.toMutableMap()
                                    val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
                                    
                                    updatedMappings[meta.messageId.toString()] = effectiveVfId
                                    updatedFileMetaIds[meta.messageId.toString()] = message.id
                                    
                                    currentManifest = currentManifest.copy(
                                        fileMappings = updatedMappings,
                                        fileMetadataIds = updatedFileMetaIds
                                    )
                                    shouldApplyMeta = true
                                }
                            }
                            if (shouldApplyMeta) {
                                scheduleSaveLocalManifest()
                                if (meta.fileName.isNotBlank() && getLocalFileRename(meta.messageId, chatId) == null) {
                                    saveLocalFileRename(meta.messageId, chatId, meta.fileName)
                                }
                                if (meta.originalTimestamp > 0L) {
                                    saveLocalFileOriginalTime(meta.messageId, chatId, meta.originalTimestamp)
                                }
                                scope.launch {
                                    if (effectiveVfId == "0" || virtualFolderLivesIn(effectiveVfId, savedMessagesChatId) ||
                                        !currentManifest.virtualFolders.containsKey(effectiveVfId)
                                    ) {
                                        driveDao.updateVirtualParentInChat(meta.messageId, savedMessagesChatId, effectiveVfId)
                                    }
                                    val effectiveName = getLocalFileRename(meta.messageId, chatId) ?: meta.fileName
                                    if (effectiveName.isNotBlank()) {
                                        driveDao.renameItem(meta.messageId, chatId, effectiveName)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) { }
            }
        }

        // Only files uploaded through TeleNest belong to the drive. Photos, videos and files that were
        // posted from Telegram itself (Saved Messages, the user's own channels) stay out of the app.
        val messageCaption = when (content) {
            is TdApi.MessageDocument -> content.caption?.text.orEmpty()
            is TdApi.MessagePhoto -> content.caption?.text.orEmpty()
            is TdApi.MessageVideo -> content.caption?.text.orEmpty()
            is TdApi.MessageAudio -> content.caption?.text.orEmpty()
            is TdApi.MessageAnimation -> content.caption?.text.orEmpty()
            else -> ""
        }
        val messageRawFileName = when (content) {
            is TdApi.MessageDocument -> content.document?.fileName.orEmpty()
            is TdApi.MessageVideo -> content.video?.fileName.orEmpty()
            is TdApi.MessageAudio -> content.audio?.fileName.orEmpty()
            else -> ""
        }
        if (!isAppManagedFile(chatId, message.id, messageCaption, messageRawFileName)) return null

        return when (content) {
            is TdApi.MessageDocument -> {
                val doc = content.document ?: return null
                val docFile = doc.document ?: return null
                val caption = content.caption?.text.orEmpty()
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = resolveFileName(
                    messageId = message.id,
                    chatId = chatId,
                    caption = caption,
                    rawTelegramFileName = doc.fileName.orEmpty(),
                    splitOriginalName = splitInfo?.originalName,
                    fallbackName = "Document_${message.id}"
                )
                val extMime = FileUtils.getMimeType(cleanName)
                val docMime = doc.mimeType.orEmpty()
                val mimeType = if (docMime == "application/octet-stream" || docMime.isBlank() || extMime != "application/octet-stream") {
                    if (extMime != "application/octet-stream") extMime else docMime.ifBlank { "application/octet-stream" }
                } else {
                    docMime
                }
                
                val thumb = doc.thumbnail
                val thumbFile = thumb?.file
                if (thumbFile != null && thumbFile.local?.path.orEmpty().isEmpty() && thumbFile.local?.canBeDownloaded == true) {
                    telegramClient.send(TdApi.DownloadFile(thumbFile.id, 1, 0, 0, false))
                }

                val isEmptyZero = !isEncrypted && SplitCaption.isEmptyZeroCaption(caption)
                val logicalSize = if (isEmptyZero) 0L else docFile.expectedSize

                DriveItemEntity(
                    message.id, cleanName, logicalSize, mimeType, docFile.id, chatId, false,
                    thumbnailPath = thumbFile?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = docFile.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = resolveOriginalTimestamp(message.id, chatId, caption, message.date),
                    thumbnailFileId = thumbFile?.id,
                    remoteUniqueId = docFile.remote?.uniqueId,
                    thumbnailRemoteUniqueId = thumbFile?.remote?.uniqueId,
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(chatId, message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessagePhoto -> {
                val photoObj = content.photo ?: return null
                val caption = content.caption?.text.orEmpty()
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val sizes = photoObj.sizes?.filterNotNull().orEmpty()
                if (sizes.isEmpty()) return null
                // Grid picture: the smallest size that is still sharp in a cell (about 800 px, Telegram
                // type "x"); the first size is only 90-320 px and looked blurry.
                val thumb = sizes.filter { maxOf(it.width, it.height) >= 640 }.minByOrNull { it.width * it.height }
                    ?: sizes.maxByOrNull { it.width * it.height }
                val full = sizes.lastOrNull()?.photo
                
                val thumbPhoto = thumb?.photo
                if (thumbPhoto != null && thumbPhoto.local?.path.orEmpty().isEmpty() && thumbPhoto.local?.canBeDownloaded == true) {
                    telegramClient.send(TdApi.DownloadFile(thumbPhoto.id, 1, 0, 0, false))
                }

                val photoName = resolveFileName(
                    messageId = message.id,
                    chatId = chatId,
                    caption = caption,
                    rawTelegramFileName = "",
                    splitOriginalName = null,
                    fallbackName = "Photo_${message.id}.jpg"
                )

                DriveItemEntity(
                    message.id, photoName, full?.expectedSize ?: 0L, "image/jpeg", full?.id ?: 0, chatId, false,
                    thumbnailPath = thumbPhoto?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = full?.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = resolveOriginalTimestamp(message.id, chatId, caption, message.date),
                    thumbnailFileId = thumbPhoto?.id,
                    remoteUniqueId = full?.remote?.uniqueId,
                    thumbnailRemoteUniqueId = thumbPhoto?.remote?.uniqueId,
                    virtualParentId = getAndEnsureVirtualFolder(chatId, message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageVideo -> {
                val vid = content.video ?: return null
                val vidFile = vid.video ?: return null
                val caption = content.caption?.text.orEmpty()
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = resolveFileName(
                    messageId = message.id,
                    chatId = chatId,
                    caption = caption,
                    rawTelegramFileName = vid.fileName.orEmpty(),
                    splitOriginalName = splitInfo?.originalName,
                    fallbackName = "Video_${message.id}.mp4"
                )
                val vidMime = vid.mimeType.orEmpty()
                val mimeType = if (vidMime == "application/octet-stream" || vidMime.isBlank()) FileUtils.getMimeType(cleanName) else vidMime
                
                val thumb = vid.thumbnail
                val thumbFile = thumb?.file
                if (thumbFile != null && thumbFile.local?.path.orEmpty().isEmpty() && thumbFile.local?.canBeDownloaded == true) {
                    telegramClient.send(TdApi.DownloadFile(thumbFile.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, cleanName, vidFile.expectedSize, mimeType, vidFile.id, chatId, false,
                    thumbnailPath = thumbFile?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = vidFile.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = resolveOriginalTimestamp(message.id, chatId, caption, message.date),
                    thumbnailFileId = thumbFile?.id,
                    remoteUniqueId = vidFile.remote?.uniqueId,
                    thumbnailRemoteUniqueId = thumbFile?.remote?.uniqueId,
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(chatId, message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageAudio -> {
                val aud = content.audio ?: return null
                val audFile = aud.audio ?: return null
                val caption = content.caption?.text.orEmpty()
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = resolveFileName(
                    messageId = message.id,
                    chatId = chatId,
                    caption = caption,
                    rawTelegramFileName = aud.fileName.orEmpty(),
                    splitOriginalName = splitInfo?.originalName,
                    fallbackName = "Audio_${message.id}.mp3"
                )
                val audMime = aud.mimeType.orEmpty()
                val mimeType = if (audMime == "application/octet-stream" || audMime.isEmpty()) FileUtils.getMimeType(cleanName) else audMime
                DriveItemEntity(
                    message.id, cleanName, audFile.expectedSize, mimeType, audFile.id, chatId, false,
                    localPath = audFile.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = resolveOriginalTimestamp(message.id, chatId, caption, message.date),
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(chatId, message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted,
                    remoteUniqueId = audFile.remote?.uniqueId
                )
            }
            is TdApi.MessageAnimation -> {
                val anim = content.animation ?: return null
                val animFile = anim.animation ?: return null
                val caption = content.caption?.text.orEmpty()
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                
                val thumb = anim.thumbnail
                val thumbFile = thumb?.file
                if (thumbFile != null && thumbFile.local?.path.orEmpty().isEmpty() && thumbFile.local?.canBeDownloaded == true) {
                    telegramClient.send(TdApi.DownloadFile(thumbFile.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, cleanEncryptedFileName("Animation_${message.id}.mp4"), animFile.expectedSize, "video/mp4", animFile.id, chatId, false,
                    thumbnailPath = thumbFile?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = animFile.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = resolveOriginalTimestamp(message.id, chatId, caption, message.date),
                    thumbnailFileId = thumbFile?.id,
                    remoteUniqueId = animFile.remote?.uniqueId,
                    thumbnailRemoteUniqueId = thumbFile?.remote?.uniqueId,
                    virtualParentId = getAndEnsureVirtualFolder(chatId, message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageVoiceNote -> {
                val voiceFile = content.voiceNote?.voice ?: return null
                DriveItemEntity(message.id, "Voice_${message.id}.ogg", voiceFile.expectedSize, "audio/ogg", voiceFile.id, chatId, false, localPath = voiceFile.local?.path?.takeIf { it.isNotEmpty() }, createdAt = message.date.toLong() * 1000, virtualParentId = "0", isSecure = isSecureFolder, isEncrypted = isSecureFolder, remoteUniqueId = voiceFile.remote?.uniqueId)
            }
            is TdApi.MessageVideoNote -> {
                val noteFile = content.videoNote?.video ?: return null
                DriveItemEntity(message.id, "VideoNote_${message.id}.mp4", noteFile.expectedSize, "video/mp4", noteFile.id, chatId, false, localPath = noteFile.local?.path?.takeIf { it.isNotEmpty() }, createdAt = message.date.toLong() * 1000, virtualParentId = "0", isSecure = isSecureFolder, isEncrypted = isSecureFolder, remoteUniqueId = noteFile.remote?.uniqueId)
            }
            else -> null
        }?.let { entity ->
            // In the trash only when a user put it (or a folder above it) there. A file whose folder
            // is not read yet is NOT trashed: it stays hidden until the folder is known.
            val trashedTime = derivedFileTrashTime(chatId, message.id, entity.virtualParentId, entity.splitGroupId)
            val starred = ItemMarksLogic.isStarred(currentItems()[fileMarkKey(chatId, message.id)])
            entity.copy(isTrashed = trashedTime != null, trashedAt = trashedTime, isStarred = starred)
        }
    }

    // History pagination is now bounded by HistoryPaginationGuard instead of a fixed message cap (#29).

    private val appCaptionFileNamePattern = Regex("^[^\\n\\r]{1,255}\\.[A-Za-z0-9]{1,10}$")

    /**
     * True when a message is a file TeleNest uploaded. Every TeleNest upload carries the file name as
     * its caption (plus tags such as [VF:], [OTIME:], [ENC] or a split marker), or is recorded in the
     * drive's manifest. Files sent from Telegram itself have no caption or a normal text caption.
     * Hidden files are only left out of the app; nothing is deleted from Telegram.
     */
    private fun isAppManagedFile(chatId: Long, messageId: Long, caption: String, rawFileName: String): Boolean {
        val chat = if (chatId == 0L) savedMessagesChatId else chatId
        if (pendingSendMetaMap.containsKey(SendKey(activeSlot(), chat, messageId)) || recentlyCreatedMessageIds.containsKey(chat to messageId)) return true
        if (currentManifest.secureFolderChatIds.contains(chatId)) return true
        val text = caption.trim()
        if (text.contains("[TD_SPLIT|") || text.contains("[VF:") || text.contains("[OTIME:") || text.contains("[ENC]") || text.contains(SplitCaption.EMPTY_ZERO_TAG)) return true
        val key = messageId.toString()
        if (currentManifest.fileMappings.containsKey(key) || currentManifest.fileMetadataIds.containsKey(key)) return true
        if (currentManifest.trashedFileIds.containsKey("${chat}_$messageId") || currentManifest.trashedFileIds.containsKey("${chatId}_$messageId")) return true
        if (currentManifest.splitFileMasters.values.any { messageId in it.partMessageIds }) return true
        if (getLocalFileRename(messageId, chatId) != null || currentManifest.fileRenames.containsKey("${chat}_$messageId")) return true
        if (text.isEmpty()) return false
        if (rawFileName.isNotBlank() && text.equals(rawFileName.trim(), ignoreCase = true)) return true
        return appCaptionFileNamePattern.matches(text)
    }

    /** True for channels and groups that TeleNest created as folders (or that hold TeleNest folders). */
    private fun isAppFolderChat(chatId: Long, description: String?): Boolean {
        if (currentManifest.secureFolderChatIds.contains(chatId)) return true
        val desc = description.orEmpty()
        // "TeleNest" and "TeleDrive" stay forever: every folder made before the rename carries them.
        if (desc.contains("TeleEndless", ignoreCase = true) ||
            desc.contains("TeleNest", ignoreCase = true) ||
            desc.contains("TeleDrive", ignoreCase = true)
        ) return true
        if (currentManifest.trashedFolderIds.containsKey(chatId.toString())) return true
        val id = chatId.toString()
        return currentManifest.virtualFolders.values.any { it.parentId == id }
    }

    /** Removes a non-TeleNest chat that an older version listed as a folder (app database only). */
    private suspend fun hideNonAppFolder(chatId: Long) {
        try {
            driveDao.deleteItemCompletely(chatId, savedMessagesChatId)
            driveDao.deleteItemCompletely(chatId, 0L)
            driveDao.deleteItemsByChat(chatId)
        } catch (e: Exception) {
            Log.w("DriveRepo", "hideNonAppFolder failed: ${e.message}")
        }
    }

    /**
     * The virtual folder of a file message. In order: an upload in progress, the place a user chose
     * (item marks, with chat), this phone's own record (with chat), the caption tag of the message
     * itself, the shared folder list of older versions. That last list is keyed by message id only
     * and the same id exists in every channel, so it is only used when its folder lives in this chat.
     */
    private fun getAndEnsureVirtualFolder(chatId: Long, messageId: Long, caption: String): String {
        val chat = if (chatId == 0L) savedMessagesChatId else chatId
        val pendingId = pendingSendMetaMap[SendKey(activeSlot(), chat, messageId)]?.virtualFolderId
        val markId = currentItems()[fileMarkKey(chat, messageId)]?.takeIf { it.vfAt > 0L }?.vf
        val localVfId = getLocalFileVirtualParent(messageId, chat)
        val tagId = parseVirtualFolderTag(caption)?.takeIf { it != "0" }?.takeIf { vf ->
            virtualFolderLivesIn(vf, chat) ||
                (chat == savedMessagesChatId && !currentManifest.virtualFolders.containsKey(vf) && !driveStructureComplete)
        }
        val legacyId = currentManifest.fileMappings[messageId.toString()]?.takeIf { it != "0" }?.takeIf { vf ->
            virtualFolderLivesIn(vf, chat) ||
                // Folder not read yet: the list was written for Saved Messages files.
                (chat == savedMessagesChatId && !currentManifest.virtualFolders.containsKey(vf) && !driveStructureComplete)
        }
        var finalId = (pendingId ?: markId ?: localVfId ?: tagId ?: legacyId ?: "0").ifBlank { "0" }

        if (finalId != "0") {
            val existingFolder = currentManifest.virtualFolders[finalId]
            if (existingFolder?.name?.startsWith("Recovered_") == true) return "0"
            // Everything has been read and the folder still does not exist (its data was removed
            // outside the app): show the file at the top level instead of hiding it.
            if (driveStructureComplete && pendingId == null && finalId.startsWith("vf_") &&
                existingFolder == null && !currentManifest.deletedFolderIds.containsKey(finalId)
            ) {
                finalId = "0"
            }
        }
        if (finalId != "0" && chat == savedMessagesChatId && currentManifest.fileMappings[messageId.toString()] != finalId) {
            synchronized(manifestLock) {
                val updatedMappings = currentManifest.fileMappings.toMutableMap()
                updatedMappings[messageId.toString()] = finalId
                currentManifest = currentManifest.copy(fileMappings = updatedMappings)
            }
        }
        return finalId
    }

    private val preloadedChannelIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private fun processDiscoveredFolder(chat: TdApi.Chat) {
        val type = chat.type
        if (type is TdApi.ChatTypeSupergroup) {
            val isKnownSecure = currentManifest.secureFolderChatIds.contains(chat.id)
            val isPrivateGroup = !type.isChannel
            telegramClient.send(TdApi.GetSupergroup(type.supergroupId)) { sgResult ->
                if (sgResult is TdApi.Supergroup) {
                    val status = sgResult.status
                    val isCreator = status is TdApi.ChatMemberStatusCreator
                    val isSecure = isKnownSecure || (isPrivateGroup && isCreator && currentManifest.secureFolderChatIds.contains(chat.id))
                    
                    if (isCreator || status is TdApi.ChatMemberStatusAdministrator) {
                        val sgCreatedMs = if (sgResult.date > 0) sgResult.date.toLong() * 1000L else 0L
                        scope.launch {
                            val fullInfo = sendTdSuspend(TdApi.GetSupergroupFullInfo(type.supergroupId)) as? TdApi.SupergroupFullInfo
                            // Unknown (request failed): keep what is there and try again on the next sync.
                            if (fullInfo == null && !isKnownSecure) return@launch
                            if (!isAppFolderChat(chat.id, fullInfo?.description)) {
                                hideNonAppFolder(chat.id)
                                return@launch
                            }
                            val existing = driveDao.getItemById(chat.id, savedMessagesChatId)
                            val finalCreatedAt = if (sgCreatedMs > 0L) sgCreatedMs else (existing?.createdAt ?: System.currentTimeMillis())
                            val manifestTrashedAt = currentManifest.trashedFolderIds[chat.id.toString()]
                            val isTrashed = (existing?.isTrashed == true) || (manifestTrashedAt != null)
                            val trashedAt = existing?.trashedAt ?: manifestTrashedAt
                            driveDao.insertItems(
                                listOf(
                                    DriveItemEntity(
                                        chat.id,
                                        existing?.name?.takeIf { it.isNotBlank() } ?: chat.title,
                                        0,
                                        "folder",
                                        0,
                                        savedMessagesChatId,
                                        true,
                                        isStarred = existing?.isStarred ?: false,
                                        createdAt = finalCreatedAt,
                                        isSecure = isSecure,
                                        isTrashed = isTrashed,
                                        trashedAt = trashedAt,
                                        isOffline = existing?.isOffline ?: false,
                                        offlinePath = existing?.offlinePath
                                    )
                                )
                            )
                            if (preloadedChannelIds.add(chat.id)) {
                                loadAllDriveItems(chat.id)
                            }
                        }
                    }
                }
            }
        } else if (type is TdApi.ChatTypeBasicGroup) {
            val isKnownSecure = currentManifest.secureFolderChatIds.contains(chat.id)
            telegramClient.send(TdApi.GetBasicGroup(type.basicGroupId)) { bgResult ->
                if (bgResult is TdApi.BasicGroup) {
                    val status = bgResult.status
                    val isCreator = status is TdApi.ChatMemberStatusCreator
                    val isSecure = isKnownSecure || isCreator
                    if (isCreator || status is TdApi.ChatMemberStatusAdministrator) {
                        val fallbackDateMs = chat.lastMessage?.date?.toLong()?.times(1000L) ?: 0L
                        scope.launch {
                            val fullInfo = sendTdSuspend(TdApi.GetBasicGroupFullInfo(type.basicGroupId)) as? TdApi.BasicGroupFullInfo
                            if (fullInfo == null && !isKnownSecure) return@launch
                            if (!isAppFolderChat(chat.id, fullInfo?.description)) {
                                hideNonAppFolder(chat.id)
                                return@launch
                            }
                            val existing = driveDao.getItemById(chat.id, savedMessagesChatId)
                            val finalCreatedAt = existing?.createdAt ?: if (fallbackDateMs > 0L) fallbackDateMs else System.currentTimeMillis()
                            val manifestTrashedAt = currentManifest.trashedFolderIds[chat.id.toString()]
                            val isTrashed = (existing?.isTrashed == true) || (manifestTrashedAt != null)
                            val trashedAt = existing?.trashedAt ?: manifestTrashedAt
                            driveDao.insertItems(
                                listOf(
                                    DriveItemEntity(
                                        chat.id,
                                        existing?.name?.takeIf { it.isNotBlank() } ?: chat.title,
                                        0,
                                        "folder",
                                        0,
                                        savedMessagesChatId,
                                        true,
                                        isStarred = existing?.isStarred ?: false,
                                        createdAt = finalCreatedAt,
                                        isSecure = isSecure,
                                        isTrashed = isTrashed,
                                        trashedAt = trashedAt,
                                        isOffline = existing?.isOffline ?: false,
                                        offlinePath = existing?.offlinePath
                                    )
                                )
                            )
                            if (preloadedChannelIds.add(chat.id)) {
                                loadAllDriveItems(chat.id)
                            }
                        }
                    }
                }
            }
        }
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val nowMs = System.currentTimeMillis()
        val tempId = -(System.nanoTime() and 0x3FFF_FFFF_FFFFL).coerceAtLeast(1L)
        val tempKey = "pending_ch_$tempId"

        // Show immediately on Home root while Telegram creates the channel in the background.
        val optimistic = OptimisticHomeFolder(
            tempKey = tempKey,
            slot = slot,
            targetChatId = savedMessagesChatId,
            targetVirtualParentId = "0",
            folder = DriveItem.Folder(
                id = tempId,
                parentChatId = savedMessagesChatId,
                name = trimmed,
                telegramChatId = tempId,
                isStarred = false,
                isVirtual = false,
                virtualId = null,
                virtualParentId = "0",
                isSecure = false,
                createdAt = nowMs,
                isCreating = true
            )
        )
        _optimisticFolders.update { it + optimistic }

        scope.launch {
            val result = withTimeoutOrNull(30_000L) {
                sendForAccount(slot, TdApi.CreateNewSupergroupChat(trimmed, false, true, DRIVE_FOLDER_DESCRIPTION, null, 0, false))
            }
            var createdChat: TdApi.Chat? = result as? TdApi.Chat
            if (createdChat == null && result == null) {
                // Timed out waiting for TDLib response (B18): verify chat list before removing the ghost folder.
                val chatsRes = withTimeoutOrNull(15_000L) {
                    sendForAccount(slot, TdApi.GetChats(TdApi.ChatListMain(), 100))
                } as? TdApi.Chats
                val chatIds = chatsRes?.chatIds ?: longArrayOf()
                for (cid in chatIds) {
                    val c = withTimeoutOrNull(5_000L) { sendForAccount(slot, TdApi.GetChat(cid)) } as? TdApi.Chat ?: continue
                    if (c.title.equals(trimmed, ignoreCase = false)) {
                        val sgId = (c.type as? TdApi.ChatTypeSupergroup)?.supergroupId ?: 0L
                        val full = if (sgId != 0L) {
                            withTimeoutOrNull(5_000L) { sendForAccount(slot, TdApi.GetSupergroupFullInfo(sgId)) } as? TdApi.SupergroupFullInfo
                        } else null
                        if (full?.description?.contains(DRIVE_FOLDER_DESCRIPTION, ignoreCase = true) == true) {
                            createdChat = c
                            break
                        }
                    }
                }
            }
            if (createdChat != null) {
                val chat = createdChat
                val finalName = chat.title.ifBlank { trimmed }
                _optimisticFolders.update { list ->
                    list.map { item ->
                        if (item.tempKey == tempKey) {
                            item.copy(
                                confirmedChatId = chat.id,
                                folder = item.folder.copy(
                                    id = chat.id,
                                    telegramChatId = chat.id,
                                    name = finalName,
                                    isCreating = false
                                )
                            )
                        } else item
                    }
                }
                val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
                slotDao.insertItems(
                    listOf(
                        DriveItemEntity(
                            id = chat.id,
                            name = finalName,
                            size = 0,
                            mimeType = "folder",
                            telegramFileId = 0,
                            parentChatId = savedMessagesChatId,
                            isFolder = true,
                            isStarred = false,
                            createdAt = nowMs,
                            isSecure = false
                        )
                    )
                )
                launchDefaultChannelLogoBestEffort(slot, chat)
            } else {
                _optimisticFolders.update { list -> list.filterNot { it.tempKey == tempKey } }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.folder_create_failed), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Best-effort: sets the default 512x512 TeleEndless logo on a newly created Drive channel
     * folder without ever blocking creation or modifying existing channels/photos.
     */
    private fun launchDefaultChannelLogoBestEffort(slot: String, chat: TdApi.Chat) {
        if (chat.id == 0L || chat.photo != null) return
        val cleanSlot = slot.ifBlank { "default" }
        scope.launch(Dispatchers.IO) {
            com.awd.teledrive.core.utils.ChannelLogoHelper.applyDefaultLogoForNewChannel(
                isNewlyCreated = true,
                chatId = chat.id,
                hasExistingPhoto = chat.photo != null,
                prepareFile = { com.awd.teledrive.core.utils.ChannelLogoHelper.prepareDefaultLogoJpeg(context) },
                setPhoto = { chatId, file ->
                    val req = TdApi.SetChatPhoto(
                        chatId,
                        TdApi.InputChatPhotoStatic(TdApi.InputFileLocal(file.absolutePath))
                    )
                    when (val res = withTimeoutOrNull(20_000L) { sendForAccount(cleanSlot, req) }) {
                        is TdApi.Ok -> true
                        is TdApi.Error -> {
                            Log.w("DriveRepo", "Could not set Drive channel logo: ${res.code} ${res.message}")
                            false
                        }
                        else -> {
                            Log.w("DriveRepo", "Could not set Drive channel logo: no answer")
                            false
                        }
                    }
                },
                onWarn = { msg -> Log.w("DriveRepo", msg) }
            )
        }
    }

    fun createFolderForPicker(
        name: String,
        isVirtual: Boolean,
        parentVirtualId: String = "0",
        onCreated: (MoveCopyDestination?) -> Unit
    ) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            onCreated(null)
            return
        }
        if (isVirtual) {
            val id = "vf_${System.nanoTime()}"
            val nowSec = System.currentTimeMillis() / 1000
            val cleanParent = if (
                parentVirtualId.startsWith("vf_") ||
                (parentVirtualId != "0" && parentVirtualId.toLongOrNull() != null)
            ) {
                parentVirtualId
            } else {
                "0"
            }
            val folder = VirtualFolder(id, trimmed, cleanParent, nowSec, "virtual_folder", false, updatedAt = nowSec)
            synchronized(manifestLock) {
                val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                updatedFolders[id] = folder
                currentManifest = currentManifest.copy(virtualFolders = updatedFolders, updatedAt = nowSec)
                saveLocalManifest()
            }
            val targetChat = resolveTargetChatForVirtualParent(cleanParent)
            if (savedMessagesChatId != 0L) {
                val metaJson = json.encodeToString(folder)
                val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
                telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
                    if (result is TdApi.Message) {
                        synchronized(manifestLock) {
                            val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                            updatedMetaIds[id] = result.id
                            currentManifest = currentManifest.copy(folderMetadataIds = updatedMetaIds)
                            saveLocalManifest()
                            saveCloudManifest()
                        }
                    }
                }
            } else {
                saveCloudManifest()
            }
            scope.launch {
                val entities = buildVirtualFolderEntities()
                driveDao.syncVirtualFolders(entities)
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onCreated(
                        MoveCopyDestination(
                            label = trimmed,
                            isRoot = false,
                            isVirtual = true,
                            targetChatId = targetChat,
                            targetVirtualId = id
                        )
                    )
                }
            }
        } else {
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            telegramClient.send(TdApi.CreateNewSupergroupChat(trimmed, false, true, DRIVE_FOLDER_DESCRIPTION, null, 0, false)) { result ->
                if (result is TdApi.Chat) {
                    launchDefaultChannelLogoBestEffort(slot, result)
                    scope.launch {
                        driveDao.insertItems(
                            listOf(
                                DriveItemEntity(
                                    result.id,
                                    result.title.ifBlank { trimmed },
                                    0,
                                    "folder",
                                    0,
                                    savedMessagesChatId,
                                    true,
                                    isStarred = false,
                                    createdAt = System.currentTimeMillis(),
                                    isSecure = false
                                )
                            )
                        )
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            onCreated(
                                MoveCopyDestination(
                                    label = result.title.ifBlank { trimmed },
                                    isRoot = false,
                                    isVirtual = false,
                                    targetChatId = result.id,
                                    targetVirtualId = "0"
                                )
                            )
                        }
                    }
                } else {
                    scope.launch(Dispatchers.Main) { onCreated(null) }
                }
            }
        }
    }

    fun createSecureFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        telegramClient.send(TdApi.CreateNewSupergroupChat(trimmed, false, false, SECURE_FOLDER_DESCRIPTION, null, 0, false)) { result ->
            if (result is TdApi.Chat) {
                synchronized(manifestLock) {
                    val updatedSecureIds = currentManifest.secureFolderChatIds.toMutableSet()
                    updatedSecureIds.add(result.id)
                    currentManifest = currentManifest.copy(secureFolderChatIds = updatedSecureIds, updatedAt = System.currentTimeMillis() / 1000)
                    saveLocalManifest()
                    saveCloudManifest()
                }
                scope.launch {
                    driveDao.insertItems(
                        listOf(
                            DriveItemEntity(
                                id = result.id,
                                name = result.title.ifBlank { trimmed },
                                size = 0,
                                mimeType = "folder",
                                telegramFileId = 0,
                                parentChatId = savedMessagesChatId,
                                isFolder = true,
                                isStarred = false,
                                createdAt = System.currentTimeMillis(),
                                isSecure = true
                            )
                        )
                    )
                }
            }
        }
    }

    private fun seedIncomingPlaceholderForUploadJob(job: UploadJob): String {
        homeIncomingUploadStore.findByJobKey(job.key)?.let { return it.id }
        val incomingId = "job_${job.key}"
        if (homeIncomingUploadStore.get(incomingId) == null) {
            val mime = FileUtils.getMimeType(job.fileName)
            val order = if (job.selectionOrder > 0L) job.selectionOrder else uploadOrderSeq.incrementAndGet()
            homeIncomingUploadStore.upsert(
                HomeIncomingUpload(
                    id = incomingId,
                    slot = job.slot.ifBlank { "default" },
                    targetChatId = job.chatId,
                    targetVirtualFolderId = IncomingUploadMatcher.normalizeVirtualFolder(job.virtualFolderId),
                    fileName = job.fileName,
                    mimeType = mime,
                    totalSize = job.size,
                    encrypted = job.encrypt,
                    sendAsDirectMedia = job.sendAsDirectMedia,
                    phase = HomeIncomingPhase.WAITING,
                    jobKey = job.key,
                    retryUri = job.sourceUri,
                    retryFilePath = job.sourcePath.takeIf { it.isNotBlank() },
                    stagedFromUri = !job.sourceUri.isNullOrBlank(),
                    createdAt = job.createdAt,
                    selectionOrder = order
                )
            )
            val existingFile = job.sourcePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
            if (existingFile != null) {
                homeIncomingUploadStore.generateThumbnailAsync(incomingId, null, existingFile, mime, job.fileName)
            }
        }
        return incomingId
    }

    private fun seedIncomingPlaceholderForSplitJob(job: SplitUploadJob): String {
        homeIncomingUploadStore.findBySplitGroup(job.groupId)?.let { return it.id }
        val incomingId = "split_${job.groupId}"
        if (homeIncomingUploadStore.get(incomingId) == null) {
            val mime = FileUtils.getMimeType(job.fileName)
            homeIncomingUploadStore.upsert(
                HomeIncomingUpload(
                    id = incomingId,
                    slot = job.slot.ifBlank { "default" },
                    targetChatId = job.chatId,
                    targetVirtualFolderId = IncomingUploadMatcher.normalizeVirtualFolder(job.virtualFolderId),
                    fileName = job.fileName,
                    mimeType = mime,
                    totalSize = job.totalSize,
                    encrypted = job.encrypt,
                    phase = HomeIncomingPhase.WAITING,
                    progress = if (job.doneIds.isNotEmpty()) IncomingUploadMatcher.splitProgress(job.doneIds.size, job.partCount, 0f) else 0f,
                    splitGroupId = job.groupId,
                    totalParts = job.partCount,
                    doneParts = job.doneIds.size,
                    retryFilePath = job.sourcePath,
                    createdAt = job.createdAt
                )
            )
            homeIncomingUploadStore.generateThumbnailAsync(incomingId, null, File(job.sourcePath), mime, job.fileName)
        }
        return incomingId
    }

    fun onRealFolderFilesObserved(slot: String, files: List<DriveItem.File>) {
        if (homeIncomingUploadStore.uploads.value.isEmpty()) return
        val realIds = files.mapTo(HashSet(files.size)) { it.id }
        val completedSplits = files.mapNotNullTo(HashSet()) { f ->
            f.splitGroupId?.takeIf { !f.isSplitUploadPending && !f.splitIncomplete }
        }
        homeIncomingUploadStore.onRealFilesObserved(slot, realIds, completedSplits)
    }

    private fun syncHomeUploadServiceHold() {
        val activeStagingCount = activeStagingJobs.size
        if (activeStagingCount > 0) {
            transferRepository.holdService(
                homeUploadStagingHoldKey,
                context.getString(R.string.uploading_file, "($activeStagingCount)")
            )
        } else {
            transferRepository.releaseService(homeUploadStagingHoldKey)
        }
    }

    /**
     * Vault-parity queue-first Home upload batch submission (T-UPLOAD-02):
     * 1. All chosen files appear immediately as QUEUED placeholders (0 ms wait) in exact selection order.
     * 2. ALL items enqueue directly into the in-memory bounded upload worker queue (3 lanes, max 1 big)
     *    with ZERO pre-enqueue staging copy and ZERO predecessor gate chain.
     * 3. Each worker performs a single-pass copy (for URIs) directly into the durable job dir with live
     *    byte progress and per-chunk cancel checks so the first file starts within < 1 second.
     */
    fun submitHomeUploadBatch(
        sources: List<PendingUploadSource>,
        chatId: Long?,
        virtualFolderId: String?,
        encryptFile: Boolean,
        sendAsDirectMedia: Boolean
    ) {
        if (sources.isEmpty()) return
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val resolvedVf = IncomingUploadMatcher.normalizeVirtualFolder(virtualFolderId)
        val resolvedTargetChat = chatId?.takeIf { it != 0L } ?: savedMessagesChatId
        val shouldEncrypt = encryptFile ||
            (resolvedTargetChat != 0L && isChatSecure(resolvedTargetChat)) ||
            (resolvedVf != "0" && isVirtualFolderSecure(resolvedVf))

        val baseTime = System.currentTimeMillis()
        val resolvedTimestamps = com.awd.teledrive.core.utils.FileTimestampResolver.resolveBatchMillis(
            candidates = sources.map { src ->
                src.originalTimestampMillis.takeIf { com.awd.teledrive.core.utils.FileTimestampResolver.isPlausible(it, baseTime) }
                    ?: (src as? PendingUploadSource.FromFile)?.let {
                        com.awd.teledrive.core.utils.FileTimestampResolver.extractFromFile(it.file, it.displayName, it.mimeType)
                    }
            },
            batchBaseMs = baseTime
        )
        val entries = sources.mapIndexed { idx, source ->
            val id = "inc_${System.nanoTime()}_$idx"
            val fromUri = source as? PendingUploadSource.FromUri
            val fromFile = source as? PendingUploadSource.FromFile
            val itemTimestamp = resolvedTimestamps[idx]
            val order = uploadOrderSeq.incrementAndGet()
            val stampedSource = when (source) {
                is PendingUploadSource.FromUri -> source.copy(originalTimestampMillis = itemTimestamp)
                is PendingUploadSource.FromFile -> source.copy(originalTimestampMillis = itemTimestamp)
            }
            val placeholder = HomeIncomingUpload(
                id = id,
                slot = slot,
                targetChatId = resolvedTargetChat,
                targetVirtualFolderId = resolvedVf,
                fileName = source.displayName,
                mimeType = source.mimeType.ifBlank { FileUtils.getMimeType(source.displayName) },
                totalSize = source.sizeBytes.coerceAtLeast(0L),
                encrypted = shouldEncrypt,
                sendAsDirectMedia = sendAsDirectMedia,
                phase = HomeIncomingPhase.WAITING,
                progress = 0f,
                retryUri = fromUri?.uri?.toString(),
                retryFilePath = fromFile?.file?.absolutePath,
                stagedFromUri = fromUri != null,
                createdAt = itemTimestamp,
                selectionOrder = order
            )
            placeholder to stampedSource
        }

        // 1. Placeholders appear in the target folder and Transfers on the very next frame.
        homeIncomingUploadStore.addBatch(entries.map { it.first })
        startTransferService()
        UploadLifecycleLogger.enqueue(
            key = entries.first().first.id,
            count = entries.size,
            totalBytes = entries.sumOf { it.first.totalSize }
        )

        // 2. Take persistable URI permissions off UI thread so restart-resume can read queued URIs.
        val uriPermissions = entries.mapNotNull { (placeholder, source) ->
            (source as? PendingUploadSource.FromUri)?.let { placeholder.id to it.uri }
        }
        if (uriPermissions.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                uriPermissions.forEach { (id, uri) ->
                    if (id !in cancelledIncomingIds && !transferRepository.cancelAllPressedSince(baseTime)) {
                        tryTakePersistableReadPermission(id, uri)
                    }
                }
            }
        }

        // 3. Kick off non-blocking thumbnails for already-local files only.
        entries.forEach { (placeholder, source) ->
            if (source is PendingUploadSource.FromFile && source.file.length() > 0L) {
                homeIncomingUploadStore.generateThumbnailAsync(
                    id = placeholder.id,
                    sourceUri = null,
                    sourceFile = source.file,
                    mimeType = placeholder.mimeType,
                    fileName = placeholder.fileName
                )
            }
        }

        // 4. Queue-first: enqueue ALL items directly in exact selectionOrder (ZERO staging barrier, ZERO gate chain!).
        entries.forEach { (placeholder, source) ->
            launchHomeIncomingUpload(
                placeholder = placeholder,
                source = source,
                submittedAtMs = baseTime
            )
        }
    }

    private fun tryTakePersistableReadPermission(incomingId: String, uri: android.net.Uri): Boolean {
        return try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            persistedUploadUris[incomingId] = uri
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun releasePersistedReadPermission(incomingId: String) {
        val uri = persistedUploadUris.remove(incomingId) ?: return
        // Only release if no other active/queued incoming placeholder holds the exact same URI.
        val stillInUse = persistedUploadUris.values.any { it == uri }
        if (!stillInUse) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    }

    private fun launchHomeIncomingUpload(
        placeholder: HomeIncomingUpload,
        source: PendingUploadSource,
        submittedAtMs: Long = System.currentTimeMillis()
    ) {
        cancelledIncomingIds.remove(placeholder.id)
        val itemTimestamp = source.originalTimestampMillis.takeIf { it > 0L } ?: placeholder.createdAt
        val order = if (placeholder.selectionOrder > 0L) placeholder.selectionOrder else uploadOrderSeq.incrementAndGet()

        if (placeholder.id in cancelledIncomingIds || transferRepository.cancelAllPressedSince(submittedAtMs)) {
            homeIncomingUploadStore.markCancelled(placeholder.id)
            scope.launch(Dispatchers.IO) { releasePersistedReadPermission(placeholder.id) }
            return
        }

        when (source) {
            is PendingUploadSource.FromFile -> {
                uploadFile(
                    filePath = source.file.absolutePath,
                    originalFileName = source.displayName,
                    chatId = placeholder.targetChatId.takeIf { it != 0L },
                    virtualFolderId = placeholder.targetVirtualFolderId,
                    encryptFile = placeholder.encrypted,
                    sendAsDirectMedia = placeholder.sendAsDirectMedia,
                    incomingId = placeholder.id,
                    stagedFromUri = false,
                    originalTimestampMillis = itemTimestamp,
                    submittedAtMs = submittedAtMs,
                    selectionOrder = order,
                    onFinished = { scope.launch(Dispatchers.IO) { releasePersistedReadPermission(placeholder.id) } }
                )
            }
            is PendingUploadSource.FromUri -> {
                enqueueHomeUriUpload(
                    placeholder = placeholder,
                    source = source,
                    itemTimestamp = itemTimestamp,
                    order = order,
                    submittedAtMs = submittedAtMs
                )
            }
        }
    }

    /**
     * Queue-first URI upload enqueue (T-UPLOAD-02):
     * Enqueues directly into [TransferRepository]'s in-memory upload queue so workers pick up items
     * immediately and stream-copy URI -> jobDir/f/<safeName> in ONE single pass inside the worker lane.
     * Persists a lightweight URI-backed [UploadJob] off the hot path for kill-mid-upload recovery.
     */
    private fun enqueueHomeUriUpload(
        placeholder: HomeIncomingUpload,
        source: PendingUploadSource.FromUri,
        itemTimestamp: Long,
        order: Long,
        submittedAtMs: Long
    ) {
        val targetChatId = placeholder.targetChatId.takeIf { it != 0L } ?: savedMessagesChatId
        if (targetChatId == 0L) {
            val waitCancel = kotlinx.coroutines.CompletableDeferred<Unit>()
            activeStagingCancels[placeholder.id] = waitCancel
            val waitJob = scope.launch {
                try {
                    fetchFiles()
                    val chatDeferred = kotlinx.coroutines.CompletableDeferred<Long>()
                    val chatWaiter = scope.launch {
                        runCatching { chatDeferred.complete(_savedMessagesChatIdFlow.first { it != 0L }) }
                    }
                    val resolvedChat = try {
                        kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                            kotlinx.coroutines.selects.select<Long?> {
                                waitCancel.onAwait { null }
                                chatDeferred.onAwait { it }
                            }
                        }
                    } finally {
                        chatWaiter.cancel()
                    }
                    if (placeholder.id in cancelledIncomingIds ||
                        waitCancel.isCompleted ||
                        transferRepository.cancelAllPressedSince(submittedAtMs)
                    ) {
                        homeIncomingUploadStore.markCancelled(placeholder.id)
                        releasePersistedReadPermission(placeholder.id)
                        return@launch
                    }
                    if (resolvedChat != null && resolvedChat != 0L) {
                        enqueueHomeUriUpload(
                            placeholder = placeholder.copy(targetChatId = resolvedChat),
                            source = source,
                            itemTimestamp = itemTimestamp,
                            order = order,
                            submittedAtMs = submittedAtMs
                        )
                    } else {
                        homeIncomingUploadStore.markFailed(placeholder.id, context.getString(R.string.incoming_phase_failed))
                        releasePersistedReadPermission(placeholder.id)
                    }
                } finally {
                    activeStagingCancels.remove(placeholder.id, waitCancel)
                    activeStagingJobs.remove(placeholder.id)
                    syncHomeUploadServiceHold()
                }
            }
            activeStagingJobs[placeholder.id] = waitJob
            syncHomeUploadServiceHold()
            return
        }

        val resolvedVf = IncomingUploadMatcher.normalizeVirtualFolder(placeholder.targetVirtualFolderId)
        val shouldEncrypt = placeholder.encrypted ||
            isChatSecure(targetChatId) ||
            (resolvedVf != "0" && isVirtualFolderSecure(resolvedVf))
        val uploadSlot = placeholder.slot.ifBlank { accountDatabaseManager.activeSlotId.value.ifBlank { "default" } }

        // Large split files (> 1950 MB): copy straight into splitJobStore.jobDir/source inside a worker coroutine (single pass).
        if (source.sizeBytes > FileUtils.MAX_FILE_SIZE) {
            launchSplitUriUpload(
                placeholder = placeholder,
                source = source,
                targetChatId = targetChatId,
                resolvedVf = resolvedVf,
                shouldEncrypt = shouldEncrypt,
                itemTimestamp = itemTimestamp,
                submittedAtMs = submittedAtMs
            )
            return
        }

        val uploadSignature = if (source.sizeBytes > 0L) {
            "$targetChatId|$resolvedVf|${source.displayName}|${source.sizeBytes}"
        } else {
            "$targetChatId|$resolvedVf|${source.displayName}|uri:${source.uri}"
        }
        if (!inFlightUploads.add(uploadSignature)) {
            homeIncomingUploadStore.remove(placeholder.id)
            reportDuplicateSkipped()
            scope.launch(Dispatchers.IO) { releasePersistedReadPermission(placeholder.id) }
            return
        }

        val vfTag = if (resolvedVf != "0") "[VF:$resolvedVf]" else ""
        val otimeTag = if (itemTimestamp > 0L) "[OTIME:$itemTimestamp]" else ""
        val combinedTags = listOf(vfTag, otimeTag).filter { it.isNotEmpty() }.joinToString("")
        val captionText = if (combinedTags.isNotEmpty()) "${source.displayName} $combinedTags" else source.displayName
        val jobKey = "j${System.nanoTime()}_$order"
        homeIncomingUploadStore.bindJobKey(placeholder.id, jobKey)
        runningUploadJobs.add(jobKey)

        // Persist lightweight URI-backed journal off the hot path for kill-mid-upload recovery.
        // Re-check permanentlyCancelledJobKeys both before AND after write so fast cancel never resurrects a journal.
        val initialJob = UploadJob(
            key = jobKey,
            slot = uploadSlot,
            fileName = source.displayName,
            chatId = targetChatId,
            virtualFolderId = resolvedVf.takeIf { it != "0" },
            encrypt = shouldEncrypt,
            sendAsDirectMedia = placeholder.sendAsDirectMedia,
            originalTimestampMillis = itemTimestamp,
            size = source.sizeBytes.coerceAtLeast(0L),
            sourcePath = "",
            caption = captionText,
            createdAt = submittedAtMs,
            selectionOrder = order,
            sourceUri = source.uri.toString()
        )
        scope.launch(Dispatchers.IO) {
            if (jobKey !in permanentlyCancelledJobKeys &&
                placeholder.id !in cancelledIncomingIds &&
                !transferRepository.cancelAllPressedSince(submittedAtMs)
            ) {
                // T-UPLOAD-03: saveIfAbsent prevents an async initial write from overwriting
                // sourcePath/sentCaption/remoteUniqueId already written by the upload worker.
                runCatching { uploadJobStore.saveIfAbsent(initialJob) }
                if (jobKey in permanentlyCancelledJobKeys ||
                    placeholder.id in cancelledIncomingIds ||
                    transferRepository.cancelAllPressedSince(submittedAtMs)
                ) {
                    runCatching { uploadJobStore.delete(jobKey) }
                }
            }
        }

        uploadSinglePart(
            filePath = "",
            originalFileName = source.displayName,
            targetChatId = targetChatId,
            caption = captionText,
            virtualFolderId = resolvedVf.takeIf { it != "0" },
            encryptFile = shouldEncrypt,
            sendAsDirectMedia = placeholder.sendAsDirectMedia,
            originalTimestampMillis = itemTimestamp,
            onUploadFinished = {
                inFlightUploads.remove(uploadSignature)
                scope.launch(Dispatchers.IO) { releasePersistedReadPermission(placeholder.id) }
            },
            jobKey = jobKey,
            incomingId = placeholder.id,
            stagedFromUri = true,
            submittedAtMs = submittedAtMs,
            selectionOrder = order,
            sourceUri = source.uri,
            expectedSizeBytes = source.sizeBytes
        )
    }

    private fun launchSplitUriUpload(
        placeholder: HomeIncomingUpload,
        source: PendingUploadSource.FromUri,
        targetChatId: Long,
        resolvedVf: String,
        shouldEncrypt: Boolean,
        itemTimestamp: Long,
        submittedAtMs: Long
    ) {
        val cancelSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
        activeStagingCancels[placeholder.id] = cancelSignal
        val job = scope.launch {
            var stagedFile: File? = null
            var enqueued = false
            fun isCancelledHere(): Boolean =
                cancelSignal.isCompleted ||
                    placeholder.id in cancelledIncomingIds ||
                    transferRepository.cancelAllPressedSince(submittedAtMs)
            try {
                bigStagingSemaphore.acquire()
                try {
                    if (isCancelledHere()) throw UploadCancelled()
                    homeIncomingUploadStore.updateProgress(placeholder.id, HomeIncomingPhase.PREPARING, 0f)
                    if (source.sizeBytes > 0L) {
                        FileUtils.requireSpace(source.sizeBytes, context.cacheDir)
                    }
                    val stageDir = File.createTempFile("stage_", ".tmp", context.cacheDir)
                    check(stageDir.delete() && stageDir.mkdir())
                    val outFile = File(stageDir, SafeFileName.of(source.displayName))
                    val input = HomeUploadPipeline.openUriStreamWithTimeout(
                        context = context,
                        uri = source.uri,
                        scope = scope,
                        cancelSignal = cancelSignal,
                        isCancelled = ::isCancelledHere
                    )
                    HomeUploadPipeline.copyStreamCancellable(
                        input = input,
                        targetFile = outFile,
                        expectedBytes = source.sizeBytes,
                        scope = scope,
                        cancelSignal = cancelSignal,
                        isCancelled = ::isCancelledHere
                    )
                    if (com.awd.teledrive.core.utils.FileTimestampResolver.isPlausible(itemTimestamp)) {
                        runCatching { outFile.setLastModified(itemTimestamp) }
                    }
                    stagedFile = outFile
                } finally {
                    bigStagingSemaphore.release()
                }
                val ready = stagedFile
                if (ready != null && !isCancelledHere()) {
                    enqueued = true
                    uploadFile(
                        filePath = ready.absolutePath,
                        originalFileName = source.displayName,
                        chatId = targetChatId,
                        virtualFolderId = resolvedVf.takeIf { it != "0" },
                        encryptFile = shouldEncrypt,
                        sendAsDirectMedia = placeholder.sendAsDirectMedia,
                        incomingId = placeholder.id,
                        stagedFromUri = true,
                        originalTimestampMillis = itemTimestamp,
                        submittedAtMs = submittedAtMs,
                        selectionOrder = placeholder.selectionOrder,
                        onFinished = { scope.launch(Dispatchers.IO) { releasePersistedReadPermission(placeholder.id) } }
                    )
                } else {
                    ready?.let { CacheFiles.deleteStagedUploadCopy(context, it) }
                    homeIncomingUploadStore.markCancelled(placeholder.id)
                    releasePersistedReadPermission(placeholder.id)
                }
            } catch (_: UploadCancelled) {
                if (!enqueued) stagedFile?.let { CacheFiles.deleteStagedUploadCopy(context, it) }
                homeIncomingUploadStore.markCancelled(placeholder.id)
                releasePersistedReadPermission(placeholder.id)
            } catch (_: HomeUploadPipeline.CopyCancelledException) {
                if (!enqueued) stagedFile?.let { CacheFiles.deleteStagedUploadCopy(context, it) }
                homeIncomingUploadStore.markCancelled(placeholder.id)
                releasePersistedReadPermission(placeholder.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!enqueued) stagedFile?.let { CacheFiles.deleteStagedUploadCopy(context, it) }
                if (isCancelledHere()) homeIncomingUploadStore.markCancelled(placeholder.id)
                releasePersistedReadPermission(placeholder.id)
                throw e
            } catch (e: Exception) {
                if (!enqueued) stagedFile?.let { CacheFiles.deleteStagedUploadCopy(context, it) }
                val msg = e.message ?: context.getString(R.string.incoming_phase_failed)
                homeIncomingUploadStore.markFailed(placeholder.id, msg)
                releasePersistedReadPermission(placeholder.id)
            } finally {
                activeStagingCancels.remove(placeholder.id, cancelSignal)
                activeStagingJobs.remove(placeholder.id)
                syncHomeUploadServiceHold()
            }
        }
        activeStagingJobs[placeholder.id] = job
        syncHomeUploadServiceHold()
        if (placeholder.id in cancelledIncomingIds || transferRepository.cancelAllPressedSince(submittedAtMs)) {
            cancelSignal.complete(Unit)
            job.cancel()
        }
    }

    /**
     * Vault-class instant, permanent Cancel All for Home uploads (T-UPLOAD-02):
     * - Runs ONLY O(N) in-memory flags + single atomic store update on the caller thread (< 1 ms, ZERO disk I/O!).
     * - Deletes all persisted journals, staged copies, and permissions in parallel on [Dispatchers.IO]
     *   so cancelled items can NEVER resurrect on reconnect/relaunch.
     */
    fun cancelAllHomeUploads(stage: String = "cancel_all_uploads") {
        val reqMs = System.currentTimeMillis()
        val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val activeItems = homeIncomingUploadStore.uploads.value.filter { it.isActive }
        val stagingIds = LinkedHashSet<String>().apply {
            addAll(activeItems.map { it.id })
            addAll(activeStagingCancels.keys)
            addAll(activeStagingJobs.keys)
        }
        if (activeItems.isNotEmpty() || stagingIds.isNotEmpty()) {
            UploadLifecycleLogger.cancelReq("home_all", maxOf(activeItems.size, stagingIds.size))
        }
        stagingIds.forEach { id ->
            cancelledIncomingIds.add(id)
            activeStagingCancels.remove(id)?.complete(Unit)
            activeStagingJobs.remove(id)?.cancel()
        }
        val jobKeysToDelete = LinkedHashSet<String>()
        activeItems.forEach { item ->
            item.jobKey?.let { key ->
                permanentlyCancelledJobKeys.add(key)
                jobKeysToDelete.add(key)
            }
        }
        // ONE atomic UI state update: all active folder placeholders vanish immediately!
        homeIncomingUploadStore.markAllActiveCancelled()
        syncHomeUploadServiceHold()
        if (activeItems.isNotEmpty() || stagingIds.isNotEmpty()) {
            UploadLifecycleLogger.cancelVisible("home_all", activeItems.size, System.currentTimeMillis() - reqMs)
        }

        // All disk I/O, journal deletion, staged file cleanup, and split job cleanup run off UI thread in parallel.
        scope.launch(Dispatchers.IO) {
            stagingIds.forEach { id -> releasePersistedReadPermission(id) }
            activeItems.forEach { item ->
                if (item.transferKey == null) {
                    transferRepository.recordUploadOperationDiag(
                        diagKey = "staging_${item.id}",
                        status = TransferRepository.Status.CANCELLED,
                        startWallMs = item.createdAt,
                        bytesDone = 0L,
                        totalBytes = item.totalSize,
                        cancelStage = stage
                    )
                }
                item.retryFilePath?.let { path ->
                    runCatching { CacheFiles.deleteStagedUploadCopy(context, File(path)) }
                }
                item.splitGroupId?.let { groupId ->
                    if (groupId !in activeSplitGroups) {
                        cleanupStoppedSplitJob(groupId)
                    }
                }
            }
            val diskJobs = runCatching { uploadJobStore.loadAll() }.getOrDefault(emptyList())
                .filter { it.slot.ifBlank { "default" } == activeSlot }
            diskJobs.forEach { job ->
                permanentlyCancelledJobKeys.add(job.key)
                jobKeysToDelete.add(job.key)
            }
            val deleteTasks = jobKeysToDelete.map { key ->
                launch(Dispatchers.IO) { runCatching { uploadJobStore.delete(key) } }
            }
            deleteTasks.forEach { it.join() }

            runCatching { splitJobStore.loadAll() }.getOrDefault(emptyList())
                .filter { it.slot.ifBlank { "default" } == activeSlot && it.groupId !in activeSplitGroups }
                .forEach { job -> cleanupStoppedSplitJob(job.groupId) }

            if (activeItems.isNotEmpty() || jobKeysToDelete.isNotEmpty()) {
                UploadLifecycleLogger.cleanupDone(
                    key = "home_all",
                    count = maxOf(activeItems.size, jobKeysToDelete.size),
                    latencyMs = System.currentTimeMillis() - reqMs
                )
            }
        }
    }

    fun cancelHomeIncomingUpload(incomingId: String, triggerTransferCancel: Boolean = true) {
        val reqMs = System.currentTimeMillis()
        cancelledIncomingIds.add(incomingId)
        activeStagingCancels.remove(incomingId)?.complete(Unit)
        activeStagingJobs.remove(incomingId)?.cancel()
        val item = homeIncomingUploadStore.get(incomingId)
        item?.jobKey?.let { permanentlyCancelledJobKeys.add(it) }
        homeIncomingUploadStore.remove(incomingId)
        syncHomeUploadServiceHold()
        if (item == null) {
            scope.launch(Dispatchers.IO) { releasePersistedReadPermission(incomingId) }
            return
        }

        if (triggerTransferCancel) {
            item.transferKey?.let { transferRepository.cancelTransfer(it) }
        }
        item.splitGroupId?.let { groupId ->
            if (triggerTransferCancel) {
                transferRepository.cancelTransfer("split_lane_$groupId")
            }
        }

        // All disk I/O (journal delete, staged copy delete, permission release, orphan message cleanup) runs off UI thread.
        scope.launch(Dispatchers.IO) {
            releasePersistedReadPermission(incomingId)
            item.jobKey?.let { key ->
                val savedJob = runCatching { uploadJobStore.load(key) }.getOrNull()
                runCatching { uploadJobStore.delete(key) }
                if (key !in runningUploadJobs && savedJob != null && savedJob.sentCaption != null) {
                    val copies = runCatching { findUploadCopies(savedJob) }.getOrNull().orEmpty()
                    val toDelete = copies.filter { it !is SentCopy.Sent }.map { it.messageId }
                    if (toDelete.isNotEmpty()) {
                        val gone = deleteMessagesConfirmed(savedJob.slot, savedJob.chatId, toDelete)
                        if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == savedJob.slot) {
                            gone.forEach { driveDao.deleteItemCompletely(it, savedJob.chatId) }
                        }
                    }
                }
            }
            if (item.transferKey == null) {
                transferRepository.recordUploadOperationDiag(
                    diagKey = "staging_${item.id}",
                    status = TransferRepository.Status.CANCELLED,
                    startWallMs = item.createdAt,
                    bytesDone = 0L,
                    totalBytes = item.totalSize,
                    cancelStage = "staging"
                )
                item.retryFilePath?.let { path ->
                    runCatching { CacheFiles.deleteStagedUploadCopy(context, File(path)) }
                }
            }
            item.splitGroupId?.let { groupId ->
                if (groupId !in activeSplitGroups) {
                    cleanupStoppedSplitJob(groupId)
                }
            }
            UploadLifecycleLogger.cleanupDone(incomingId, 1, System.currentTimeMillis() - reqMs)
        }
    }

    private fun cleanupStoppedSplitJob(groupId: String) {
        scope.launch {
            val saved = runCatching { splitJobStore.load(groupId) }.getOrNull()
            if (saved != null) {
                val ids = LinkedHashSet<Long>(saved.doneIds)
                findPartCopies(saved.slot, saved.chatId, saved.groupId, saved.partCount)
                    ?.values?.flatten()?.forEach { ids += it.messageId }
                if (ids.isNotEmpty()) {
                    val gone = deleteMessagesConfirmed(saved.slot, saved.chatId, ids.toList())
                    if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == saved.slot) {
                        gone.forEach { driveDao.deleteItemCompletely(it, saved.chatId) }
                    }
                }
            }
            runCatching { splitJobStore.delete(groupId) }
            splitRetryDelayMs.remove(groupId)
            setSplitStatus(groupId, null)
            transferRepository.removeTransfer(splitPausedKey(groupId))
        }
    }

    /**
     * Explicit reconcile action for an `UNCONFIRMED` Home upload (T-UPLOAD-03):
     * checks Room + Telegram chat history first. Marks `COMPLETED` if already on Telegram;
     * only unlocks explicit "Upload again" (`verifiedAbsent = true`) if Telegram answered cleanly
     * and proved the file is truly absent.
     */
    fun checkHomeIncomingUpload(incomingId: String) {
        val item = homeIncomingUploadStore.get(incomingId) ?: return
        if (item.phase == HomeIncomingPhase.COMPLETED || item.phase == HomeIncomingPhase.CANCELLED) return
        if (item.phase == HomeIncomingPhase.CONFIRMING) return
        homeIncomingUploadStore.markConfirming(
            incomingId,
            statusDetail = context.getString(R.string.incoming_phase_checking)
        )
        scope.launch(Dispatchers.IO) {
            val startedMs = System.currentTimeMillis()
            val savedJob = item.jobKey?.let { runCatching { uploadJobStore.load(it) }.getOrNull() }
            val target = buildReconcileTargetFromIncoming(item, savedJob)
            UploadLifecycleLogger.reconcileAttempt(incomingId, attempt = 1, connected = tdConnectionReady)
            when (val probe = reconcileUploadMessage(target)) {
                is ReconcileProbeResult.Found -> {
                    UploadLifecycleLogger.reconcileHit(
                        key = incomingId,
                        source = probe.source,
                        matchKind = probe.confidence.name.lowercase(),
                        pages = probe.pagesScanned,
                        elapsedMs = System.currentTimeMillis() - startedMs
                    )
                    persistReconciledUpload(item, savedJob, probe.message)
                    homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = probe.message.id)
                    item.jobKey?.let { jk ->
                        runCatching { uploadJobStore.delete(jk) }
                        runningUploadJobs.remove(jk)
                    }
                    item.transferKey?.let { transferRepository.removeTransfer(it) }
                }
                is ReconcileProbeResult.Unreachable -> {
                    UploadLifecycleLogger.reconcileMiss(
                        key = incomingId,
                        reason = "unreachable",
                        attempts = 1,
                        elapsedMs = System.currentTimeMillis() - startedMs
                    )
                    homeIncomingUploadStore.markUnconfirmed(
                        id = incomingId,
                        statusDetail = context.getString(R.string.incoming_phase_unconfirmed_unreachable),
                        verifiedAbsent = false
                    )
                }
                is ReconcileProbeResult.NotFound -> {
                    UploadLifecycleLogger.reconcileMiss(
                        key = incomingId,
                        reason = "verified_absent",
                        attempts = 1,
                        elapsedMs = System.currentTimeMillis() - startedMs
                    )
                    homeIncomingUploadStore.markUnconfirmed(
                        id = incomingId,
                        statusDetail = context.getString(R.string.incoming_phase_unconfirmed_absent),
                        verifiedAbsent = true
                    )
                }
            }
        }
    }

    fun retryHomeIncomingUpload(incomingId: String, forceAfterVerifiedAbsent: Boolean = false) {
        val item = homeIncomingUploadStore.get(incomingId) ?: return
        // T-UPLOAD-03: Never allow retry while actively confirming with Telegram.
        if (item.isConfirming) return
        // T-UPLOAD-03: Unconfirmed rows must reconcile via "Check again" first; only allow re-upload
        // after reconcile explicitly proved absence from Telegram (`verifiedAbsent == true`).
        if (item.isUnconfirmed && !(forceAfterVerifiedAbsent && item.verifiedAbsent)) {
            checkHomeIncomingUpload(incomingId)
            return
        }
        val canProceed = if (item.isUnconfirmed) item.canUploadAgainAfterVerifiedAbsent else item.canRetry
        if (!canProceed) {
            scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                Toast.makeText(context, R.string.incoming_retry_source_missing, Toast.LENGTH_SHORT).show()
            }
            return
        }
        cancelledIncomingIds.remove(incomingId)
        item.transferKey?.let { transferRepository.removeTransfer(it) }

        // B8: Split job retry checks whether the file is already complete before re-uploading.
        val splitGroup = item.splitGroupId
        if (!splitGroup.isNullOrBlank()) {
            homeIncomingUploadStore.resetForRetry(incomingId)
            if (currentManifest.splitFileMasters.containsKey(splitGroup)) {
                runCatching { splitJobStore.delete(splitGroup) }
                splitRetryDelayMs.remove(splitGroup)
                setSplitStatus(splitGroup, null)
                homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = null, splitGroupId = splitGroup)
                return
            }
            val savedSplit = runCatching { splitJobStore.load(splitGroup) }.getOrNull()
            if (savedSplit != null && savedSplit.sourcePath != null && File(savedSplit.sourcePath).isFile) {
                if (activeSplitGroups.add(splitGroup)) {
                    scope.launch {
                        try {
                            if (runSplitJob(savedSplit, resumed = true, incomingId = incomingId)) {
                                scheduleSplitRetry(splitGroup)
                            }
                        } finally {
                            activeSplitGroups.remove(splitGroup)
                        }
                    }
                }
                return
            }
        }

        // T-UPLOAD-03: Hard reconcile gate BEFORE ANY single-part retry (covers journal AND fallback URI/file paths!)
        // so an already-landed file can NEVER be duplicated by tapping Retry / Upload again.
        homeIncomingUploadStore.markConfirming(
            incomingId,
            statusDetail = context.getString(R.string.incoming_phase_checking)
        )
        scope.launch(Dispatchers.IO) {
            val savedJob = item.jobKey?.let { runCatching { uploadJobStore.load(it) }.getOrNull() }
            val hadSendAttempt = !item.expectedCaption.isNullOrBlank() ||
                !savedJob?.sentCaption.isNullOrBlank() ||
                item.attemptStartedAtMs > 0L ||
                (savedJob?.sentAt ?: 0L) > 0L
            if (hadSendAttempt) {
                val target = buildReconcileTargetFromIncoming(item, savedJob)
                when (val probe = reconcileUploadMessage(target)) {
                    is ReconcileProbeResult.Found -> {
                        UploadLifecycleLogger.retryBlockedDuplicate(incomingId, probe.source)
                        persistReconciledUpload(item, savedJob, probe.message)
                        homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = probe.message.id)
                        item.jobKey?.let { jk ->
                            runCatching { uploadJobStore.delete(jk) }
                            runningUploadJobs.remove(jk)
                        }
                        return@launch
                    }
                    is ReconcileProbeResult.Unreachable -> {
                        if (item.isUnconfirmed) {
                            homeIncomingUploadStore.markUnconfirmed(
                                id = incomingId,
                                statusDetail = context.getString(R.string.incoming_phase_unconfirmed_unreachable),
                                verifiedAbsent = false
                            )
                            return@launch
                        }
                    }
                    is ReconcileProbeResult.NotFound -> Unit
                }
            }

            if (incomingId in cancelledIncomingIds) {
                homeIncomingUploadStore.markCancelled(incomingId)
                return@launch
            }
            homeIncomingUploadStore.resetForRetry(incomingId)

            // A1 + B8: For journal-backed small uploads, reuse/replace the existing journal (never create a second journal).
            val existingJobKey = item.jobKey
            if (!existingJobKey.isNullOrBlank()) {
                if (existingJobKey in runningUploadJobs) return@launch
                val currentSavedJob = savedJob ?: runCatching { uploadJobStore.load(existingJobKey) }.getOrNull()
                if (currentSavedJob != null && currentSavedJob.sourcePath.isNotBlank() && File(currentSavedJob.sourcePath).isFile) {
                    val resetJob = uploadJobStore.update(existingJobKey) {
                        it.copy(attempts = 0)
                    } ?: currentSavedJob.copy(attempts = 0)
                    try {
                        resumeUploadJob(resetJob)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("DriveRepo", "Retry of journal ${resetJob.key} failed", e)
                        runningUploadJobs.remove(resetJob.key)
                        homeIncomingUploadStore.markFailed(incomingId, e.message ?: context.getString(R.string.incoming_phase_failed))
                    }
                    return@launch
                } else {
                    // Stale journal whose source is gone: drop it before creating a fresh upload from retryUri/retryFile.
                    runCatching { uploadJobStore.delete(existingJobKey) }
                }
            }

            val retryFile = item.retryFilePath?.let { File(it) }?.takeIf { it.isFile }
            val retryUri = item.retryUri?.takeIf { it.isNotBlank() }?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
            when {
                retryFile != null -> {
                    val refreshed = homeIncomingUploadStore.get(incomingId) ?: item
                    launchHomeIncomingUpload(
                        refreshed,
                        PendingUploadSource.FromFile(
                            file = retryFile,
                            displayName = refreshed.fileName,
                            sizeBytes = retryFile.length(),
                            mimeType = refreshed.mimeType,
                            originalTimestampMillis = refreshed.createdAt
                        )
                    )
                }
                retryUri != null -> {
                    val refreshed = homeIncomingUploadStore.get(incomingId) ?: item
                    tryTakePersistableReadPermission(incomingId, retryUri)
                    launchHomeIncomingUpload(
                        refreshed,
                        PendingUploadSource.FromUri(
                            uri = retryUri,
                            displayName = refreshed.fileName,
                            sizeBytes = refreshed.totalSize,
                            mimeType = refreshed.mimeType,
                            originalTimestampMillis = refreshed.createdAt
                        )
                    )
                }
                else -> {
                    homeIncomingUploadStore.markFailed(incomingId, context.getString(R.string.upload_source_gone))
                    scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                        Toast.makeText(context, R.string.incoming_retry_source_missing, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun removeHomeIncomingUpload(incomingId: String) {
        cancelledIncomingIds.add(incomingId)
        releasePersistedReadPermission(incomingId)
        val item = homeIncomingUploadStore.get(incomingId)
        if (item?.isActive == true) {
            cancelHomeIncomingUpload(incomingId)
            return
        }
        item?.transferKey?.let { transferRepository.removeTransfer(it) }
        item?.jobKey?.let { key ->
            if (key !in runningUploadJobs) {
                val savedJob = runCatching { uploadJobStore.load(key) }.getOrNull()
                runCatching { uploadJobStore.delete(key) }
                if (savedJob != null && savedJob.sentCaption != null) {
                    scope.launch {
                        val copies = runCatching { findUploadCopies(savedJob) }.getOrNull().orEmpty()
                        val toDelete = copies.filter { it !is SentCopy.Sent }.map { it.messageId }
                        if (toDelete.isNotEmpty()) {
                            val gone = deleteMessagesConfirmed(savedJob.slot, savedJob.chatId, toDelete)
                            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == savedJob.slot) {
                                gone.forEach { driveDao.deleteItemCompletely(it, savedJob.chatId) }
                            }
                        }
                    }
                }
            }
        }
        // B8: Removing a paused split card must clean up any already-sent parts + journal (never orphan parts in Telegram).
        item?.splitGroupId?.let { groupId ->
            if (groupId in activeSplitGroups) {
                transferRepository.cancelTransfer("split_lane_$groupId")
            } else {
                cleanupStoppedSplitJob(groupId)
            }
        }
        homeIncomingUploadStore.remove(incomingId)
    }

    fun uploadFile(
        filePath: String,
        originalFileName: String,
        chatId: Long? = null,
        virtualFolderId: String? = null,
        encryptFile: Boolean = false,
        sendAsDirectMedia: Boolean = false,
        incomingId: String? = null,
        stagedFromUri: Boolean = false,
        originalTimestampMillis: Long = 0L,
        submittedAtMs: Long = 0L,
        selectionOrder: Long = 0L,
        onFinished: (() -> Unit)? = null
    ) {
        if ((incomingId != null && incomingId in cancelledIncomingIds) ||
            (submittedAtMs > 0L && transferRepository.cancelAllPressedSince(submittedAtMs))
        ) {
            CacheFiles.deleteStagedUploadCopy(context, File(filePath))
            incomingId?.let { homeIncomingUploadStore.markCancelled(it) }
            runCatching { onFinished?.invoke() }
            return
        }
        val effectiveOrder = if (selectionOrder > 0L) selectionOrder else uploadOrderSeq.incrementAndGet()
        val targetChatId = chatId ?: savedMessagesChatId
        if (targetChatId == 0L) {
            // Saved Messages is not known yet (right after the app started): wait for it instead of
            // dropping the file without a word, unless user cancelled in the meantime.
            scope.launch {
                fetchFiles()
                val id = kotlinx.coroutines.withTimeoutOrNull(30_000L) { _savedMessagesChatIdFlow.first { it != 0L } }
                if ((incomingId != null && incomingId in cancelledIncomingIds) ||
                    (submittedAtMs > 0L && transferRepository.cancelAllPressedSince(submittedAtMs))
                ) {
                    CacheFiles.deleteStagedUploadCopy(context, File(filePath))
                    incomingId?.let { homeIncomingUploadStore.markCancelled(it) }
                    runCatching { onFinished?.invoke() }
                    return@launch
                }
                if (id != null) {
                    uploadFile(
                        filePath = filePath,
                        originalFileName = originalFileName,
                        chatId = null,
                        virtualFolderId = virtualFolderId,
                        encryptFile = encryptFile,
                        sendAsDirectMedia = sendAsDirectMedia,
                        incomingId = incomingId,
                        stagedFromUri = stagedFromUri,
                        originalTimestampMillis = originalTimestampMillis,
                        submittedAtMs = submittedAtMs,
                        selectionOrder = effectiveOrder,
                        onFinished = onFinished
                    )
                } else {
                    if (incomingId != null) {
                        homeIncomingUploadStore.markFailed(incomingId, context.getString(R.string.incoming_phase_failed))
                    }
                    transferRepository.addTransfer(
                        0, "upload_failed_" + System.nanoTime(), originalFileName, false,
                        File(filePath).length(), status = TransferRepository.Status.FAILED
                    )
                    runCatching { onFinished?.invoke() }
                }
            }
            return
        }
        val vfTag = if (virtualFolderId != null && virtualFolderId != "0") "[VF:$virtualFolderId]" else ""
        val sourceFile = File(filePath)
        val resolvedOriginalTimestampMillis = originalTimestampMillis
            .takeIf { com.awd.teledrive.core.utils.FileTimestampResolver.isPlausible(it) }
            ?: com.awd.teledrive.core.utils.FileTimestampResolver.extractFromFile(sourceFile, originalFileName)
            ?: FileUtils.extractOriginalTimestampMillis(sourceFile)
        val otimeTag = if (resolvedOriginalTimestampMillis > 0L) "[OTIME:$resolvedOriginalTimestampMillis]" else ""
        val shouldEncrypt = encryptFile || isChatSecure(targetChatId) || (virtualFolderId != null && isVirtualFolderSecure(virtualFolderId))
        // The same file (name + size) already on its way to the same folder is not sent twice (3.15.0).
        val uploadSignature = "$targetChatId|${virtualFolderId ?: "0"}|$originalFileName|${sourceFile.length()}"
        if (!inFlightUploads.add(uploadSignature)) {
            CacheFiles.deleteStagedUploadCopy(context, sourceFile)
            incomingId?.let { homeIncomingUploadStore.remove(it) }
            reportDuplicateSkipped()
            runCatching { onFinished?.invoke() }
            return
        }
        if (sourceFile.length() > FileUtils.MAX_FILE_SIZE) {
            startTransferService()
            val uploadSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val groupId = FileUtils.generateSplitGroupId()
            activeSplitGroups.add(groupId)
            val totalPartsEstimate = SplitParts.partCount(sourceFile.length(), FileUtils.MAX_FILE_SIZE)
            incomingId?.let { homeIncomingUploadStore.bindSplitGroup(it, groupId, totalPartsEstimate) }
            scope.launch {
                val totalSize = sourceFile.length()
                val placeholderId = "prep_${System.nanoTime()}"
                var saved = false
                try {
                    // The whole file goes into the job folder (private storage, never swept as cache).
                    // A part is cut from it only just before it is sent: file + one part of space.
                    val dir = splitJobStore.jobDir(groupId).apply { mkdirs() }
                    val sourceInJob = File(dir, "source")
                    val moved = CacheFiles.isStagedUploadCopy(context, sourceFile) && sourceFile.renameTo(sourceInJob)
                    val sourceSha256: String
                    if (moved) {
                        sourceFile.parentFile?.let { d -> if (d.listFiles().isNullOrEmpty()) d.delete() }
                        sourceSha256 = SplitParts.computeSha256(sourceInJob)
                    } else {
                        if (!FileUtils.hasEnoughSpace(context, totalSize + FileUtils.MAX_FILE_SIZE, dir)) {
                            splitJobStore.delete(groupId)
                            CacheFiles.deleteStagedUploadCopy(context, sourceFile)
                            val msg = context.getString(R.string.split_no_space)
                            incomingId?.let { homeIncomingUploadStore.markFailed(it, msg) }
                            transferRepository.addTransfer(
                                0, placeholderId, originalFileName, false, totalSize,
                                status = TransferRepository.Status.FAILED + ": " + msg
                            )
                            return@launch
                        }
                        transferRepository.addTransfer(0, placeholderId, originalFileName, false, totalSize, status = context.getString(R.string.splitting_file, ""))
                        sourceSha256 = copyWithProgressAndSha256(sourceFile, sourceInJob) { progress ->
                            transferRepository.updateTransferManual(placeholderId, progress, context.getString(R.string.splitting_file_perc, (progress * 100).toInt()), throttled = true)
                            incomingId?.let {
                                homeIncomingUploadStore.updateProgress(it, HomeIncomingPhase.PREPARING, (progress * 0.05f).coerceIn(0f, 0.05f))
                            }
                        }
                        transferRepository.removeTransfer(placeholderId)
                        CacheFiles.deleteStagedUploadCopy(context, sourceFile)
                    }
                    if (sourceInJob.length() != totalSize || totalSize <= 0L) throw java.io.IOException("The file changed while it was prepared")
                    val job = SplitUploadJob(
                        groupId = groupId,
                        slot = uploadSlot,
                        fileName = originalFileName,
                        chatId = targetChatId,
                        virtualFolderId = virtualFolderId,
                        encrypt = shouldEncrypt,
                        originalTimestampMillis = resolvedOriginalTimestampMillis,
                        totalSize = totalSize,
                        partCount = SplitParts.partCount(totalSize, FileUtils.MAX_FILE_SIZE),
                        createdAt = System.currentTimeMillis(),
                        sourcePath = sourceInJob.absolutePath,
                        partSize = FileUtils.MAX_FILE_SIZE,
                        sha256 = sourceSha256
                    )
                    splitJobStore.save(job)
                    saved = true
                    if (runSplitJob(job, resumed = false, incomingId = incomingId)) scheduleSplitRetry(groupId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("DriveRepo", "Split upload failed", e)
                    if (saved) {
                        // The journal is on disk: never throw a started upload away, try again later.
                        scheduleSplitRetry(groupId)
                    } else {
                        transferRepository.removeTransfer(placeholderId)
                        val msg = context.getString(R.string.split_fail)
                        incomingId?.let { homeIncomingUploadStore.markFailed(it, msg) }
                        transferRepository.addTransfer(
                            0, placeholderId + "_f", originalFileName, false, totalSize,
                            status = TransferRepository.Status.FAILED + ": " + msg
                        )
                        CacheFiles.deleteStagedUploadCopy(context, sourceFile)
                        splitJobStore.delete(groupId)
                        setSplitStatus(groupId, null)
                    }
                } finally {
                    activeSplitGroups.remove(groupId)
                    inFlightUploads.remove(uploadSignature)
                    runCatching { onFinished?.invoke() }
                }
            }
        } else {
            val combinedTags = listOf(vfTag, otimeTag).filter { it.isNotEmpty() }.joinToString("")
            val captionText = if (combinedTags.isNotEmpty()) "$originalFileName $combinedTags" else originalFileName
            val job = createUploadJob(
                accountDatabaseManager.activeSlotId.value.ifBlank { "default" }, sourceFile, originalFileName,
                targetChatId, virtualFolderId, shouldEncrypt, sendAsDirectMedia, resolvedOriginalTimestampMillis, captionText,
                selectionOrder = effectiveOrder
            )
            val release: (Long?) -> Unit = {
                inFlightUploads.remove(uploadSignature)
                runCatching { onFinished?.invoke() }
            }
            if (job != null) {
                incomingId?.let { homeIncomingUploadStore.bindJobKey(it, job.key) }
                runningUploadJobs.add(job.key)
                startJobUpload(
                    job = job,
                    onFinished = release,
                    incomingId = incomingId,
                    stagedFromUri = stagedFromUri,
                    submittedAtMs = submittedAtMs
                )
            } else {
                uploadSinglePart(
                    filePath = filePath,
                    originalFileName = originalFileName,
                    targetChatId = targetChatId,
                    caption = captionText,
                    virtualFolderId = virtualFolderId,
                    encryptFile = shouldEncrypt,
                    sendAsDirectMedia = sendAsDirectMedia,
                    originalTimestampMillis = resolvedOriginalTimestampMillis,
                    onUploadFinished = release,
                    incomingId = incomingId,
                    stagedFromUri = stagedFromUri,
                    submittedAtMs = submittedAtMs,
                    selectionOrder = effectiveOrder
                )
            }
        }
    }

    /** How one send of an upload's message ended. */
    private sealed class SendOutcome {
        data class Sent(val message: TdApi.Message) : SendOutcome()
        /** Failed; [error] is Telegram's reason when known. */
        data class Failed(val error: TdApi.Error?) : SendOutcome()
        /** Temporary message ID disappeared and confirmation could not be verified within the bounded window (T-UPLOAD-03). */
        data class Uncertain(val temporaryId: Long) : SendOutcome()
        /** No byte moved for [UPLOAD_STALL_MS] while connected. */
        object Stalled : SendOutcome()
        object Cancelled : SendOutcome()
    }

    /** Opt-in Home upload reconciliation context passed ONLY by Home single-part / resumed upload callers (Move/Copy passes null). */
    private data class HomeReconcileContext(
        val diagKey: String,
        val targetProvider: () -> HomeUploadReconcile.Target,
        val onConfirming: () -> Unit
    )

    private sealed class ReconcileProbeResult {
        data class Found(
            val message: TdApi.Message,
            val source: String,
            val confidence: HomeUploadReconcile.MatchConfidence,
            val pagesScanned: Int
        ) : ReconcileProbeResult()
        data class NotFound(val pagesScanned: Int) : ReconcileProbeResult()
        object Unreachable : ReconcileProbeResult()
    }

    /** The user cancelled this upload while it was being prepared or sent. */
    private class UploadCancelled : Exception("Cancelled by the user")

    private fun uploadSinglePart(
        filePath: String,
        originalFileName: String,
        targetChatId: Long,
        caption: String? = null,
        virtualFolderId: String? = null,
        deleteSourceAfter: Boolean = false,
        encryptFile: Boolean = false,
        sendAsDirectMedia: Boolean = false,
        originalTimestampMillis: Long = 0L,
        onMessageSent: (Long) -> Unit = {},
        /**
         * Called exactly once when this upload is over: with the final message id when Telegram
         * confirmed the message, with null when it failed, was cancelled or never ran.
         */
        onUploadFinished: ((Long?) -> Unit)? = null,
        /** A split part stays on disk when its send failed, so the upload can be resumed. */
        keepSourceOnFailure: Boolean = false,
        /** Gets the transfer key of this upload as soon as it is queued (to tell a user cancel from a failure). */
        onQueued: ((String) -> Unit)? = null,
        /** Journal of a small upload ([UploadJobStore]); it is finished or kept here (3.15.0). */
        jobKey: String? = null,
        /** Where working copies (exact name, encrypted) are made; default: the app cache. */
        workDir: java.io.File? = null,
        /** Associated Home in-folder placeholder id, if started from Home or resumed into Home. */
        incomingId: String? = null,
        /** True when this file was staged from a picker URI (used for smooth progress scaling). */
        stagedFromUri: Boolean = false,
        /** True for parts sent inside [runSplitJob], which already holds the single big upload lane. */
        bypassUploadLane: Boolean = false,
        /** Optional callback for split-part upload progress (0..1). */
        onPartProgress: ((Float) -> Unit)? = null,
        /** Original batch submission timestamp so Cancel All during staging aborts handoff. */
        submittedAtMs: Long = 0L,
        /** User selection order preserved in Transfers and UploadJobStore. */
        selectionOrder: Long = 0L,
        /** Optional content URI for queue-first single-pass copy inside the upload worker (T-UPLOAD-02). */
        sourceUri: android.net.Uri? = null,
        /** Expected byte size when [sourceUri] has not yet been copied to disk. */
        expectedSizeBytes: Long = 0L
    ) {
        startTransferService()
        val isSecure = encryptFile || isChatSecure(targetChatId) || (virtualFolderId != null && isVirtualFolderSecure(virtualFolderId))
        val password = if (isSecure) {
            secureSessionManager.decryptedPassword.value
                ?: masterPasswordService.getStoredPassword()?.also { secureSessionManager.setSessionPassword(it) }
                ?: masterPasswordService.getOrCreateDefaultPassword().also { secureSessionManager.setSessionPassword(it) }
        } else {
            null
        }

        // Create a unique key for the queue
        val tempId = "up_${System.nanoTime()}"
        val effectiveStartMs = if (submittedAtMs > 0L) submittedAtMs else System.currentTimeMillis()
        val finishReported = java.util.concurrent.atomic.AtomicBoolean(false)
        val reportFinished: (Long?) -> Unit = { id ->
            if (finishReported.compareAndSet(false, true)) runCatching { onUploadFinished?.invoke(id) }
        }
        val uploadSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val cancelSignal = transferRepository.freshCancelSignal(tempId)
        val baseDir = workDir ?: jobKey?.let { uploadJobStore.jobDir(it) } ?: context.cacheDir
        val totalFileSize = if (filePath.isNotBlank()) File(filePath).length().takeIf { it > 0L } ?: expectedSizeBytes.coerceAtLeast(0L) else expectedSizeBytes.coerceAtLeast(0L)

        runCatching { onQueued?.invoke(tempId) }
        incomingId?.let { homeIncomingUploadStore.bindTransferKey(it, tempId) }

        fun isCancelledNow(): Boolean =
            cancelSignal.isCompleted ||
                (incomingId != null && incomingId in cancelledIncomingIds) ||
                (jobKey != null && jobKey in permanentlyCancelledJobKeys) ||
                (submittedAtMs > 0L && transferRepository.cancelAllPressedSince(submittedAtMs))

        // Close cancel-before-bind race: if user already cancelled this incoming card or tapped Cancel All
        // before tempId was bound, abort cleanly without enqueueing or touching Telegram.
        if (isCancelledNow()) {
            jobKey?.let {
                permanentlyCancelledJobKeys.add(it)
                runningUploadJobs.remove(it)
                scope.launch(Dispatchers.IO) { runCatching { uploadJobStore.delete(it) } }
            }
            if (!deleteSourceAfter && filePath.isNotBlank()) {
                scope.launch(Dispatchers.IO) { runCatching { CacheFiles.deleteStagedUploadCopy(context, File(filePath)) } }
            }
            transferRepository.releaseUpload(tempId)
            if (incomingId != null && onPartProgress == null) {
                homeIncomingUploadStore.markCancelled(incomingId)
            }
            reportFinished(null)
            return
        }

        if (onPartProgress != null) {
            transferRepository.registerUploadProgressListener(tempId, onPartProgress)
        } else if (incomingId != null) {
            transferRepository.registerUploadProgressListener(tempId) { raw ->
                homeIncomingUploadStore.updateProgress(
                    incomingId,
                    HomeIncomingPhase.UPLOADING,
                    IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, raw, isSecure, stagedFromUri)
                )
            }
        }

        transferRepository.enqueueTransfer(
            fileId = 0,
            remoteUniqueId = tempId,
            fileName = originalFileName,
            isDownload = false,
            totalSize = totalFileSize,
            localPath = if (!isSecure && filePath.isNotBlank()) filePath else null,
            isBigUpload = UploadLaneScheduler.isBigFile(totalFileSize, isSplit = deleteSourceAfter),
            bypassUploadLane = bypassUploadLane,
            submittedAtMs = submittedAtMs,
            selectionOrder = selectionOrder,
            onDropped = {
                // Taken out of the queue before it ran (cancel): permanently drop journal & temp copy immediately.
                jobKey?.let {
                    permanentlyCancelledJobKeys.add(it)
                    runCatching { uploadJobStore.delete(it) }
                    runningUploadJobs.remove(it)
                }
                if (!deleteSourceAfter && filePath.isNotBlank()) {
                    runCatching { CacheFiles.deleteStagedUploadCopy(context, File(filePath)) }
                }
                transferRepository.unregisterUploadProgressListener(tempId)
                transferRepository.releaseUpload(tempId)
                if (incomingId != null && onPartProgress == null) {
                    homeIncomingUploadStore.markCancelled(incomingId)
                }
                reportFinished(null)
            }
        ) {
            var finishedMessageId: Long? = null
            var cancelled = false
            var unconfirmedOutcome = false
            var failReason: String? = null
            /** The failure will not go away by trying again (the journal is dropped). */
            var permanentFailure = false
            var tempEncFile: java.io.File? = null
            var tempStageFile: java.io.File? = null
            var tempThumbFile: java.io.File? = null
            var workingFilePath = filePath
            var handedOffToSplit = false
            fun checkCancel() {
                if (isCancelledNow()) {
                    throw UploadCancelled()
                }
            }
            try {
            checkCancel()
            UploadLifecycleLogger.workerPickup(tempId, System.currentTimeMillis() - effectiveStartMs)

            val safeDiskName = com.awd.teledrive.core.utils.SafeFileName.of(originalFileName)

            // T-UPLOAD-02: Single-pass URI materialization inside the upload worker directly into
            // jobDir/f/<safeDiskName> (exact filename already, zero double copy, zero pre-enqueue stall!).
            if (sourceUri != null && (workingFilePath.isBlank() || !java.io.File(workingFilePath).isFile)) {
                checkCancel()
                val preparingLabel = context.getString(R.string.incoming_phase_preparing)
                if (incomingId != null && onPartProgress == null) {
                    homeIncomingUploadStore.updateProgress(incomingId, HomeIncomingPhase.PREPARING, 0f)
                }
                transferRepository.updateTransferManual(tempId, 0f, preparingLabel)
                UploadLifecycleLogger.copyStart(tempId, totalFileSize)

                val knownSize = if (expectedSizeBytes > 0L) expectedSizeBytes else {
                    withTimeoutOrNull(5_000L) {
                        runCatching { context.contentResolver.openAssetFileDescriptor(sourceUri, "r")?.use { it.length } }.getOrNull()
                    } ?: -1L
                }
                checkCancel()
                val copyTargetDir = if (jobKey != null) {
                    java.io.File(uploadJobStore.jobDir(jobKey), "f").apply { mkdirs() }
                } else {
                    val d = java.io.File.createTempFile("stage_", ".tmp", context.cacheDir)
                    check(d.delete() && d.mkdir())
                    d
                }
                if (knownSize > 0L) {
                    FileUtils.requireSpace(knownSize, copyTargetDir)
                }
                val materializedFile = java.io.File(copyTargetDir, safeDiskName)
                val input = HomeUploadPipeline.openUriStreamWithTimeout(
                    context = context,
                    uri = sourceUri,
                    scope = scope,
                    cancelSignal = cancelSignal,
                    isCancelled = ::isCancelledNow
                )
                val copiedBytes = HomeUploadPipeline.copyStreamCancellable(
                    input = input,
                    targetFile = materializedFile,
                    expectedBytes = knownSize.coerceAtLeast(0L),
                    scope = scope,
                    cancelSignal = cancelSignal,
                    isCancelled = ::isCancelledNow,
                    onFirstByte = { bytes ->
                        UploadLifecycleLogger.firstByte(tempId, System.currentTimeMillis() - effectiveStartMs, bytes)
                    },
                    onProgress = { copied, expected ->
                        if (expected >= 4L * 1024L * 1024L && incomingId != null && onPartProgress == null) {
                            val pct = ((copied.toDouble() / expected.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                            homeIncomingUploadStore.updateProgress(
                                incomingId,
                                HomeIncomingPhase.PREPARING,
                                0f,
                                statusDetail = "$preparingLabel $pct%"
                            )
                        }
                    }
                )
                checkCancel()
                if (com.awd.teledrive.core.utils.FileTimestampResolver.isPlausible(originalTimestampMillis)) {
                    runCatching { materializedFile.setLastModified(originalTimestampMillis) }
                }
                workingFilePath = materializedFile.absolutePath
                if (incomingId != null && onPartProgress == null) {
                    homeIncomingUploadStore.update(incomingId) { cur ->
                        cur.copy(
                            totalSize = if (cur.totalSize <= 0L && copiedBytes > 0L) copiedBytes else cur.totalSize,
                            retryFilePath = materializedFile.absolutePath
                        )
                    }
                    if (copiedBytes > 0L && homeIncomingUploadStore.get(incomingId)?.localThumbPath.isNullOrBlank()) {
                        homeIncomingUploadStore.generateThumbnailAsync(
                            id = incomingId,
                            sourceUri = null,
                            sourceFile = materializedFile,
                            mimeType = FileUtils.getMimeType(originalFileName),
                            fileName = originalFileName
                        )
                    }
                }
                if (jobKey != null && jobKey !in permanentlyCancelledJobKeys && !isCancelledNow()) {
                    uploadJobStore.upsert(
                        key = jobKey,
                        fallback = {
                            UploadJob(
                                key = jobKey,
                                slot = uploadSlot,
                                fileName = originalFileName,
                                chatId = targetChatId,
                                virtualFolderId = virtualFolderId,
                                encrypt = isSecure,
                                sendAsDirectMedia = sendAsDirectMedia,
                                originalTimestampMillis = originalTimestampMillis,
                                size = copiedBytes,
                                sourcePath = workingFilePath,
                                caption = caption ?: originalFileName,
                                createdAt = if (submittedAtMs > 0L) submittedAtMs else System.currentTimeMillis(),
                                selectionOrder = selectionOrder,
                                sourceUri = sourceUri.toString()
                            )
                        }
                    ) { it.copy(sourcePath = workingFilePath, size = copiedBytes) }
                }
                // Edge case: picker did not report size and copied file exceeds single-message limit -> hand off to split.
                if (copiedBytes > FileUtils.MAX_FILE_SIZE) {
                    handedOffToSplit = true
                    jobKey?.let {
                        runCatching { uploadJobStore.delete(it) }
                        runningUploadJobs.remove(it)
                    }
                    transferRepository.removeTransfer(tempId)
                    uploadFile(
                        filePath = workingFilePath,
                        originalFileName = originalFileName,
                        chatId = targetChatId,
                        virtualFolderId = virtualFolderId,
                        encryptFile = isSecure,
                        sendAsDirectMedia = sendAsDirectMedia,
                        incomingId = incomingId,
                        stagedFromUri = true,
                        originalTimestampMillis = originalTimestampMillis,
                        submittedAtMs = submittedAtMs,
                        selectionOrder = selectionOrder
                    )
                    return@enqueueTransfer
                }
            }

            var finalPath = workingFilePath
            var finalCaption = caption ?: originalFileName

            // Ensure the file on disk has the exact originalFileName so TDLib preserves 100% original filename & metadata
            val sourceDiskFile = java.io.File(workingFilePath)
            if (!sourceDiskFile.isFile) {
                failReason = context.getString(R.string.upload_source_gone)
                permanentFailure = true
                return@enqueueTransfer
            }
            val resolvedOrigTs = if (originalTimestampMillis > 0L) originalTimestampMillis else FileUtils.extractOriginalTimestampMillis(sourceDiskFile)
            val isUnencryptedEmptyZero = !isSecure && sourceDiskFile.length() == 0L
            checkCancel()
            if (isUnencryptedEmptyZero) {
                // Telegram rejects 0-byte document uploads ("File must be non-empty").
                // Send a 1-byte placeholder tagged [EMPTY0]; display as 0 B and strip back to 0 B on download/offline.
                val exactNameDir = java.io.File(baseDir, "exact_${System.nanoTime()}").apply { mkdirs() }
                val placeholderFile = java.io.File(exactNameDir, safeDiskName)
                placeholderFile.writeBytes(byteArrayOf(0))
                placeholderFile.setLastModified(resolvedOrigTs)
                tempStageFile = placeholderFile
                finalPath = placeholderFile.absolutePath
                finalCaption = SplitCaption.appendEmptyZeroTag(finalCaption)
            } else if (!isSecure && !deleteSourceAfter && sourceDiskFile.name != safeDiskName &&
                FileUtils.freeBytes(baseDir) > sourceDiskFile.length() + FileUtils.SPACE_RESERVE
            ) {
                // A copy with the exact name only when it fits; otherwise the file is sent as it is.
                try {
                    val exactNameDir = java.io.File(baseDir, "exact_${System.nanoTime()}").apply { mkdirs() }
                    val exactFile = java.io.File(exactNameDir, safeDiskName)
                    sourceDiskFile.copyTo(exactFile, overwrite = true)
                    exactFile.setLastModified(resolvedOrigTs)
                    tempStageFile = exactFile
                    finalPath = exactFile.absolutePath
                } catch (_: Exception) {}
            }

            if (isSecure && password != null) {
                val originalFile = java.io.File(workingFilePath)
                // The encrypted copy is as big as the file (+ a few bytes): check before writing it.
                FileUtils.requireSpace(originalFile.length() + 1024L * 1024L, baseDir)
                try {
                    val encDir = java.io.File(baseDir, "enc_${System.nanoTime()}").apply { mkdirs() }
                    tempEncFile = java.io.File(encDir, safeDiskName)

                    if (incomingId != null && onPartProgress == null) {
                        homeIncomingUploadStore.updateProgress(incomingId, HomeIncomingPhase.LOCKING, 0f)
                    }
                    driveKeyRing.encryptFile(originalFile, tempEncFile!!) { progress ->
                        if (isCancelledNow()) throw UploadCancelled()
                        val scaledProgress = (progress * 0.99f).coerceIn(0f, 0.99f)
                        transferRepository.updateTransferManual(
                            tempId,
                            scaledProgress,
                            context.getString(R.string.encrypting_perc, (progress * 100).toInt()),
                            throttled = true
                        )
                    }
                    finalPath = tempEncFile!!.absolutePath
                    finalCaption = if (caption != null) "$caption [ENC]" else "$originalFileName [ENC]"
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException || e is UploadCancelled) throw e
                    Log.e("DriveRepo", "Encryption failed", e)
                    failReason = if (e is com.awd.teledrive.data.secure.DriveKeyRing.KeyUnavailableException) context.getString(R.string.drive_key_unavailable) else "Encryption failed"
                    return@enqueueTransfer
                }
            }
            checkCancel()

            // Synchronously bind finalPath in-memory BEFORE calling SendMessage so 0%->100% UpdateFile events always match immediately
            transferRepository.updateTransferBindingSync(tempId, tempId, 0, finalPath)
            transferRepository.updateTransferManual(tempId, 0f, TransferRepository.Status.UPLOADING)
            if (incomingId != null && onPartProgress == null) {
                homeIncomingUploadStore.updateProgress(
                    incomingId,
                    HomeIncomingPhase.UPLOADING,
                    IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, 0f, isSecure, stagedFromUri)
                )
            }

            // Build 100% lossless Telegram message content with bounded async preview thumbnail so slow/corrupt
            // media can NEVER wedge an upload lane (T-UPLOAD-02).
            val mimeType = FileUtils.getMimeType(originalFileName)
            val generatedThumbInfo = if (!isSecure && sourceDiskFile.length() > 0L && (mimeType.startsWith("image/") || mimeType.startsWith("video/"))) {
                val thumbBudgetMs = if (mimeType.startsWith("video/")) {
                    HomeUploadPipeline.VIDEO_THUMB_TIMEOUT_MS
                } else {
                    HomeUploadPipeline.IMAGE_THUMB_TIMEOUT_MS
                }
                val thumbDeferred = scope.async(Dispatchers.IO) {
                    generatePreviewThumbnail(workingFilePath, mimeType)
                }
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                val thumbResult = withTimeoutOrNull(thumbBudgetMs) {
                    kotlinx.coroutines.selects.select<Triple<String, Int, Int>?> {
                        thumbDeferred.onAwait { it }
                        cancelSignal.onAwait { null }
                    }
                }
                if (thumbResult == null) {
                    thumbDeferred.cancel()
                }
                checkCancel()
                thumbResult?.also { tempThumbFile = java.io.File(it.first) }
            } else null
            val tdInputThumb = generatedThumbInfo?.let { (thumbPath, w, h) ->
                TdApi.InputThumbnail(TdApi.InputFileLocal(thumbPath), w, h)
            }

            val formattedCaption = TdApi.FormattedText(finalCaption, emptyArray())
            val sendPath = finalPath
            fun buildContent(): TdApi.InputMessageContent = when {
                !isSecure && !isUnencryptedEmptyZero && sendAsDirectMedia && mimeType.startsWith("video/") -> {
                    TdApi.InputMessageVideo().apply {
                        video = TdApi.InputFileLocal(sendPath)
                        thumbnail = tdInputThumb
                        addedStickerFileIds = intArrayOf()
                        supportsStreaming = true
                        this.caption = formattedCaption
                    }
                }
                else -> {
                    TdApi.InputMessageDocument(TdApi.InputFileLocal(sendPath), tdInputThumb, true, formattedCaption)
                }
            }

            val resolvedVfId = virtualFolderId?.takeIf { it.isNotEmpty() } ?: "0"
            val sentPayloadBytes = java.io.File(sendPath).length().coerceAtLeast(0L)
            var currentAttemptStartedAtMs = System.currentTimeMillis()
            var currentPreSendMaxMsgId = 0L
            var lastSentFileId = 0

            fun buildReconcileTarget(): HomeUploadReconcile.Target {
                val uid = if (lastSentFileId != 0) liveFileUploadUniqueIds[uploadSlot to lastSentFileId] else null
                return HomeUploadReconcile.Target(
                    chatId = targetChatId,
                    slot = uploadSlot,
                    virtualFolderId = resolvedVfId,
                    fileName = originalFileName,
                    expectedCaption = finalCaption,
                    expectedByteSize = if (sentPayloadBytes > 0L) sentPayloadBytes else totalFileSize,
                    isEncrypted = isSecure,
                    remoteUniqueId = uid,
                    attemptStartedAtMs = currentAttemptStartedAtMs,
                    preSendMaxConfirmedMsgId = currentPreSendMaxMsgId
                )
            }

            /** Sends the message once and waits for its end (sent, failed, uncertain, stalled or cancelled). */
            suspend fun sendOnce(): Pair<String, SendOutcome> {
                telegramSendGate.awaitGlobalFloodGateOnly(uploadSlot) {
                    isCancelledNow() || activeSlot() != uploadSlot
                }
                checkCancel()
                currentPreSendMaxMsgId = capturePreSendMaxConfirmedMsgId(uploadSlot, targetChatId)
                currentAttemptStartedAtMs = System.currentTimeMillis()
                if (incomingId != null && onPartProgress == null) {
                    homeIncomingUploadStore.bindReconcileMetadata(
                        id = incomingId,
                        expectedCaption = finalCaption,
                        sentByteSize = sentPayloadBytes,
                        preSendMaxConfirmedMsgId = currentPreSendMaxMsgId,
                        attemptStartedAtMs = currentAttemptStartedAtMs
                    )
                }
                if (jobKey != null && jobKey !in permanentlyCancelledJobKeys && !isCancelledNow()) {
                    uploadJobStore.upsert(
                        key = jobKey,
                        fallback = {
                            UploadJob(
                                key = jobKey,
                                slot = uploadSlot,
                                fileName = originalFileName,
                                chatId = targetChatId,
                                virtualFolderId = virtualFolderId,
                                encrypt = isSecure,
                                sendAsDirectMedia = sendAsDirectMedia,
                                originalTimestampMillis = resolvedOrigTs,
                                size = totalFileSize,
                                sourcePath = workingFilePath,
                                caption = caption ?: originalFileName,
                                createdAt = if (submittedAtMs > 0L) submittedAtMs else currentAttemptStartedAtMs,
                                selectionOrder = selectionOrder,
                                sourceUri = sourceUri?.toString()
                            )
                        }
                    ) {
                        it.copy(
                            sourcePath = if (workingFilePath.isNotBlank()) workingFilePath else it.sourcePath,
                            sentCaption = finalCaption,
                            sentAt = currentAttemptStartedAtMs,
                            preSendMaxConfirmedMsgId = currentPreSendMaxMsgId,
                            sentByteSize = sentPayloadBytes
                        )
                    }
                }
                UploadLifecycleLogger.sendStart(tempId, System.currentTimeMillis() - effectiveStartMs)
                val sendAck = kotlinx.coroutines.CompletableDeferred<Pair<String, kotlinx.coroutines.CompletableDeferred<TdApi.Message?>?>>()
                var temporaryMessageId = 0L
                var sentFileId = 0
                var sendError: TdApi.Error? = null
                telegramClient.sendToSlot(uploadSlot, TdApi.SendMessage(targetChatId, null, null, null, null, buildContent())) { result ->
                    if (sendAck.isCompleted) return@sendToSlot
                    if (result is TdApi.Message) {
                        temporaryMessageId = result.id
                        val content = result.content
                        val file = when (content) {
                            is TdApi.MessageDocument -> content.document.document
                            is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
                            is TdApi.MessageVideo -> content.video.video
                            is TdApi.MessageAudio -> content.audio.audio
                            else -> null
                        }
                        sentFileId = file?.id ?: 0
                        lastSentFileId = sentFileId
                        // Guard SendMessage callback against cancel race: if cancelled while TDLib was
                        // preparing the message, delete & abort immediately without touching manifest/DB.
                        if (isCancelledNow()) {
                            if (sentFileId != 0) {
                                telegramClient.sendToSlot(uploadSlot, TdApi.CancelPreliminaryUploadFile(sentFileId))
                            }
                            telegramClient.sendToSlot(uploadSlot, TdApi.DeleteMessages(targetChatId, longArrayOf(result.id), true))
                            sendAck.complete(Pair(tempId, null))
                            return@sendToSlot
                        }
                        onMessageSent(result.id)
                        transferRepository.registerActiveSend(tempId, TransferRepository.ActiveSend(targetChatId, result.id, sentFileId, uploadSlot))

                        if (resolvedVfId != "0") {
                            synchronized(manifestLock) {
                                val updatedMappings = currentManifest.fileMappings.toMutableMap()
                                updatedMappings[result.id.toString()] = resolvedVfId
                                currentManifest = currentManifest.copy(fileMappings = updatedMappings)
                            }
                            scheduleSaveLocalManifest()
                        }

                        val exactOriginalSize = if (!isSecure && sourceDiskFile.exists()) {
                            sourceDiskFile.length()
                        } else null
                        saveLocalFileOriginalTime(result.id, targetChatId, resolvedOrigTs)
                        pendingSendMetaMap[SendKey(uploadSlot, targetChatId, result.id)] = PendingSendMeta(
                            fileName = originalFileName,
                            virtualFolderId = resolvedVfId,
                            isEncrypted = isSecure,
                            thumbnailPath = generatedThumbInfo?.first,
                            localPath = if (isSecure) null else workingFilePath,
                            originalTimestamp = resolvedOrigTs
                        )
                        // Insert provisional item only when no Home incoming placeholder is already representing
                        // this upload in the folder (prevents duplicate cards while uploading).
                        if (incomingId == null) {
                            scope.launch {
                                val provisionalEntity = mapMessageToEntity(targetChatId, result)
                                if (provisionalEntity != null) {
                                    driveDao.insertItemsPreservingStarred(
                                        listOf(
                                            provisionalEntity.copy(
                                                name = originalFileName,
                                                size = exactOriginalSize ?: provisionalEntity.size,
                                                virtualParentId = resolvedVfId,
                                                isEncrypted = isSecure,
                                                createdAt = resolvedOrigTs,
                                                thumbnailPath = provisionalEntity.thumbnailPath ?: generatedThumbInfo?.first
                                            )
                                        )
                                    )
                                }
                            }
                        }

                        val messageSendDeferred: kotlinx.coroutines.CompletableDeferred<TdApi.Message?>? = if (result.sendingState != null) {
                            val alreadyDone = completedMessageSends.remove(SendKey(uploadSlot, targetChatId, result.id))
                            if (alreadyDone != null) {
                                kotlinx.coroutines.CompletableDeferred<TdApi.Message?>(alreadyDone)
                            } else if (failedMessageSends.remove(SendKey(uploadSlot, targetChatId, result.id)) == true) {
                                // The failure arrived before this answer.
                                kotlinx.coroutines.CompletableDeferred<TdApi.Message?>(null)
                            } else {
                                pendingMessageSends.getOrPut(SendKey(uploadSlot, targetChatId, result.id)) { kotlinx.coroutines.CompletableDeferred() }
                            }
                        } else {
                            kotlinx.coroutines.CompletableDeferred<TdApi.Message?>(result)
                        }

                        if (file != null) {
                            val realUniqueId: String = file.remote.uniqueId.ifEmpty { tempId }
                            sendAck.complete(Pair(realUniqueId, messageSendDeferred))
                        } else {
                            sendAck.complete(Pair(tempId, messageSendDeferred))
                        }
                    } else {
                        sendError = result as? TdApi.Error
                        sendAck.complete(Pair(tempId, null))
                    }
                }

                // No answer at all (Telegram not running for this account): the file fails visibly
                // instead of holding up every file queued after it; cancel wakes immediately.
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                val ack = kotlinx.coroutines.withTimeoutOrNull(SEND_ANSWER_TIMEOUT_MS) {
                    kotlinx.coroutines.selects.select<Pair<String, kotlinx.coroutines.CompletableDeferred<TdApi.Message?>?>> {
                        sendAck.onAwait { it }
                        cancelSignal.onAwait { Pair(tempId, null) }
                    }
                } ?: Pair(tempId, null).also { sendAck.complete(it) }
                val (activeUniqueId, messageSendDeferred) = ack
                if (isCancelledNow()) {
                    // Vault-parity fire-and-forget TDLib stop: NEVER block upload lane on unbounded sendTdSuspend(DeleteMessages)!
                    if (sentFileId != 0) {
                        telegramClient.sendToSlot(uploadSlot, TdApi.CancelPreliminaryUploadFile(sentFileId))
                    }
                    if (temporaryMessageId != 0L) {
                        telegramClient.sendToSlot(uploadSlot, TdApi.DeleteMessages(targetChatId, longArrayOf(temporaryMessageId), true))
                        pendingMessageSends.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        pendingSendMetaMap.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        if (incomingId == null) {
                            scope.launch(Dispatchers.IO) { runCatching { driveDao.deleteItemCompletely(temporaryMessageId, targetChatId) } }
                        }
                    }
                    transferRepository.clearActiveSend(tempId)
                    return activeUniqueId to SendOutcome.Cancelled
                }
                if (messageSendDeferred == null) {
                    sendError?.let { err ->
                        com.awd.teledrive.core.TdErrors.retryAfterSec(err.code, err.message)?.let { retrySec ->
                            telegramSendGate.recordFloodWait(uploadSlot, targetChatId, retrySec, jobCtx = null, source = "upload_send_429")
                        }
                    }
                    return activeUniqueId to SendOutcome.Failed(sendError ?: TdApi.Error(0, "No answer from Telegram"))
                }
                if (sentFileId != 0) {
                    // Bind fileId synchronously in-memory before awaiting progress so early UpdateFile packets match immediately.
                    transferRepository.updateTransferBindingSync(tempId, activeUniqueId, sentFileId, finalPath)
                }
                // T-UPLOAD-03: Opt-in Home reconciliation context ONLY for Home single-part uploads
                // (never alters Move/Copy or split-part sends).
                val reconcileCtx = if (onPartProgress == null) {
                    HomeReconcileContext(
                        diagKey = incomingId ?: tempId,
                        targetProvider = ::buildReconcileTarget,
                        onConfirming = {
                            val confirmingText = context.getString(R.string.incoming_phase_confirming)
                            transferRepository.updateTransferManual(tempId, 0.99f, confirmingText)
                            if (incomingId != null) {
                                val uid = if (sentFileId != 0) liveFileUploadUniqueIds[uploadSlot to sentFileId] else null
                                homeIncomingUploadStore.bindReconcileMetadata(
                                    id = incomingId,
                                    expectedCaption = finalCaption,
                                    sentByteSize = sentPayloadBytes,
                                    preSendMaxConfirmedMsgId = currentPreSendMaxMsgId,
                                    attemptStartedAtMs = currentAttemptStartedAtMs,
                                    remoteUniqueId = uid
                                )
                                homeIncomingUploadStore.markConfirming(incomingId, statusDetail = confirmingText)
                            }
                        }
                    )
                } else null
                val outcome = awaitSendOutcome(
                    chatId = targetChatId,
                    temporaryId = temporaryMessageId,
                    deferred = messageSendDeferred,
                    fileId = sentFileId,
                    cancel = cancelSignal,
                    slot = uploadSlot,
                    pollIntervalMs = 4_000L,
                    reconcileContext = reconcileCtx
                )
                // T-UPLOAD-03: On SendOutcome.Uncertain, NEVER delete temporaryMessageId and NEVER strip
                // pendingSendMetaMap — a late server confirmation may still be committing.
                if (outcome !is SendOutcome.Sent && outcome !is SendOutcome.Uncertain && temporaryMessageId != 0L) {
                    if (outcome is SendOutcome.Cancelled || isCancelledNow()) {
                        // Vault-parity instant cancel: fire-and-forget TDLib stop so the upload lane unwinds in milliseconds.
                        if (sentFileId != 0) {
                            telegramClient.sendToSlot(uploadSlot, TdApi.CancelPreliminaryUploadFile(sentFileId))
                        }
                        telegramClient.sendToSlot(uploadSlot, TdApi.DeleteMessages(targetChatId, longArrayOf(temporaryMessageId), true))
                        pendingMessageSends.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        pendingSendMetaMap.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        if (incomingId == null) {
                            scope.launch(Dispatchers.IO) { runCatching { driveDao.deleteItemCompletely(temporaryMessageId, targetChatId) } }
                        }
                    } else {
                        // Bounded non-cancel failure cleanup so network issues can never wedge a lane indefinitely.
                        runCatching {
                            withTimeoutOrNull(5_000L) {
                                sendTdSuspend(TdApi.DeleteMessages(targetChatId, longArrayOf(temporaryMessageId), true))
                            }
                        }
                        pendingMessageSends.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        pendingSendMetaMap.remove(SendKey(uploadSlot, targetChatId, temporaryMessageId))
                        if (incomingId == null) {
                            runCatching { driveDao.deleteItemCompletely(temporaryMessageId, targetChatId) }
                        }
                    }
                }
                transferRepository.clearActiveSend(tempId)
                return activeUniqueId to outcome
            }

            var unconfirmedOutcome = false
            var floodWaits = 0
            var stallResends = 0
            while (true) {
                checkCancel()
                val (activeUniqueId, outcome) = sendOnce()
                when (outcome) {
                    is SendOutcome.Sent -> {
                        val sentMsg = outcome.message
                        finishedMessageId = sentMsg.id
                        recordConfirmedMessageId(uploadSlot, sentMsg.chatId, sentMsg.id)
                        val exactOriginalSize = if (!isSecure && sourceDiskFile.exists()) {
                            sourceDiskFile.length()
                        } else null
                        val mapped = mapMessageToEntity(sentMsg.chatId, sentMsg)
                        if (mapped != null) {
                            // The sharp grid preview is made right now from the file on the phone, so the new
                            // file never looks blurry and never has to be downloaded again for its preview.
                            if (sourceDiskFile.length() > 0L) {
                                makeUploadPreview(mapped.remoteUniqueId, originalFileName, java.io.File(workingFilePath), isSecure, deleteSourceAfter)
                            }
                            saveLocalFileMetadataBatch(sentMsg.id, sentMsg.chatId, originalFileName, resolvedVfId, resolvedOrigTs)
                            val workingCopy = tempEncFile != null || tempStageFile != null
                            driveDao.insertItemsPreservingStarred(
                                listOf(
                                    mapped.copy(
                                        name = originalFileName,
                                        size = exactOriginalSize ?: mapped.size,
                                        virtualParentId = resolvedVfId,
                                        isEncrypted = isSecure,
                                        createdAt = resolvedOrigTs,
                                        thumbnailPath = mapped.thumbnailPath ?: generatedThumbInfo?.first,
                                        // The working copy is deleted below: never point the item at it.
                                        localPath = if (workingCopy) null else mapped.localPath
                                    )
                                )
                            )
                        }
                        if (incomingId != null && onPartProgress == null) {
                            homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = sentMsg.id)
                        }
                        transferRepository.updateTransferManual(activeUniqueId, 1.0f, TransferRepository.Status.COMPLETED)
                        if (activeUniqueId != tempId) {
                            transferRepository.updateTransferManual(tempId, 1.0f, TransferRepository.Status.COMPLETED)
                        }
                        break
                    }
                    is SendOutcome.Uncertain -> {
                        // T-UPLOAD-03: Never declare red "Upload failed" for an uncertain confirmation!
                        unconfirmedOutcome = true
                        val observedUid = if (lastSentFileId != 0) liveFileUploadUniqueIds[uploadSlot to lastSentFileId] else null
                        if (incomingId != null && onPartProgress == null) {
                            homeIncomingUploadStore.bindReconcileMetadata(
                                id = incomingId,
                                expectedCaption = finalCaption,
                                sentByteSize = sentPayloadBytes,
                                preSendMaxConfirmedMsgId = currentPreSendMaxMsgId,
                                attemptStartedAtMs = currentAttemptStartedAtMs,
                                remoteUniqueId = observedUid
                            )
                        }
                        if (jobKey != null && observedUid != null) {
                            uploadJobStore.update(jobKey) {
                                it.copy(
                                    remoteUniqueId = observedUid,
                                    preSendMaxConfirmedMsgId = currentPreSendMaxMsgId,
                                    sentByteSize = sentPayloadBytes
                                )
                            }
                        }
                        break
                    }
                    is SendOutcome.Cancelled -> throw UploadCancelled()
                    is SendOutcome.Stalled -> {
                        // T-UPLOAD-03: Reconcile before resending on stall so an already-landed message is never duplicated.
                        if (onPartProgress == null) {
                            val probe = reconcileUploadMessage(buildReconcileTarget())
                            if (probe is ReconcileProbeResult.Found) {
                                UploadLifecycleLogger.reconcileHit(
                                    key = incomingId ?: tempId,
                                    source = probe.source,
                                    matchKind = probe.confidence.name.lowercase(),
                                    pages = probe.pagesScanned,
                                    elapsedMs = System.currentTimeMillis() - currentAttemptStartedAtMs
                                )
                                val sentMsg = probe.message
                                finishedMessageId = sentMsg.id
                                recordConfirmedMessageId(uploadSlot, sentMsg.chatId, sentMsg.id)
                                persistConfirmedSinglePartEntity(
                                    sentMsg = sentMsg,
                                    originalFileName = originalFileName,
                                    sourceDiskFile = sourceDiskFile,
                                    workingFilePath = workingFilePath,
                                    resolvedVfId = resolvedVfId,
                                    resolvedOrigTs = resolvedOrigTs,
                                    isSecure = isSecure,
                                    deleteSourceAfter = deleteSourceAfter,
                                    generatedThumbPath = generatedThumbInfo?.first,
                                    workingCopy = tempEncFile != null || tempStageFile != null
                                )
                                if (incomingId != null) {
                                    homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = sentMsg.id)
                                }
                                transferRepository.updateTransferManual(activeUniqueId, 1.0f, TransferRepository.Status.COMPLETED)
                                if (activeUniqueId != tempId) {
                                    transferRepository.updateTransferManual(tempId, 1.0f, TransferRepository.Status.COMPLETED)
                                }
                                break
                            }
                        }
                        if (stallResends < 1) {
                            stallResends++
                            Log.w("DriveRepo", "Upload of $originalFileName stalled; sending it again")
                            transferRepository.updateTransferManual(tempId, 0f, TransferRepository.Status.UPLOADING)
                            continue
                        }
                        failReason = context.getString(R.string.upload_stalled)
                        break
                    }
                    is SendOutcome.Failed -> {
                        val wait = outcome.error?.let { com.awd.teledrive.core.TdErrors.retryAfterSec(it.code, it.message) }
                        if (wait != null && floodWaits < MAX_FLOOD_WAITS) {
                            // Telegram asked to slow down: wait as long as it said, then send again
                            // (not counted as a failure; Gallery and Vault already did this).
                            floodWaits++
                            val waitSec = (wait + 1).coerceAtMost(MAX_FLOOD_WAIT_SEC)
                            val waitText = context.getString(R.string.upload_flood_wait, waitSec)
                            transferRepository.updateTransferManual(tempId, 0f, waitText)
                            if (incomingId != null && onPartProgress == null) {
                                homeIncomingUploadStore.updateProgress(incomingId, HomeIncomingPhase.WAITING, 0f, statusDetail = waitText)
                            }
                            kotlinx.coroutines.withTimeoutOrNull(waitSec * 1000L) { cancelSignal.await() }
                            checkCancel()
                            transferRepository.updateTransferManual(tempId, 0f, TransferRepository.Status.UPLOADING)
                            if (incomingId != null && onPartProgress == null) {
                                homeIncomingUploadStore.updateProgress(
                                    incomingId,
                                    HomeIncomingPhase.UPLOADING,
                                    IncomingUploadMatcher.scaledProgress(HomeIncomingPhase.UPLOADING, 0f, isSecure, stagedFromUri)
                                )
                            }
                            continue
                        }
                        Log.w(
                            "DriveRepo",
                            "Upload of $originalFileName failed (chat=$targetChatId): code=${outcome.error?.code} msg=${outcome.error?.message}"
                        )
                        failReason = outcome.error?.message?.takeIf { it.isNotBlank() } ?: "Send failed"
                        break
                    }
                }
            }
            } catch (e: UploadCancelled) {
                cancelled = true
            } catch (e: HomeUploadPipeline.CopyCancelledException) {
                cancelled = true
            } catch (e: SecurityException) {
                Log.w("DriveRepo", "Read permission lost while reading $originalFileName: ${e.message}")
                failReason = context.getString(R.string.upload_permission_lost)
                permanentFailure = true
            } catch (e: FileUtils.NotEnoughSpaceException) {
                failReason = context.getString(
                    R.string.not_enough_space,
                    android.text.format.Formatter.formatShortFileSize(context, e.needed),
                    android.text.format.Formatter.formatShortFileSize(context, e.free)
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DriveRepo", "Upload of $originalFileName failed", e)
                failReason = e.message?.takeIf { it.isNotBlank() } ?: "Upload failed"
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (handedOffToSplit) {
                        transferRepository.unregisterUploadProgressListener(tempId)
                        transferRepository.releaseUpload(tempId)
                        reportFinished(null)
                        return@withContext
                    }
                    if (isCancelledNow()) {
                        cancelled = true
                        jobKey?.let { permanentlyCancelledJobKeys.add(it) }
                    }
                    if (cancelled) {
                        transferRepository.updateTransferManual(tempId, 0f, TransferRepository.Status.CANCELLED)
                    } else if (unconfirmedOutcome) {
                        // T-UPLOAD-03: Remove active transfer entry without recording a false FAILED status.
                        transferRepository.removeTransfer(tempId)
                    } else if (finishedMessageId == null) {
                        transferRepository.updateTransferManual(tempId, 0f, TransferRepository.Status.FAILED + ": " + (failReason ?: "Upload failed"))
                    }
                    // Preserve a local retry copy safely: NEVER move a journal-owned file while its
                    // journal stays alive; only copy out to durable retry storage if the journal is
                    // being dropped after hitting UPLOAD_JOB_MAX_ATTEMPTS.
                    var preservedRetryPath: String? = null
                    val doneForJournal = finishedMessageId != null || cancelled || permanentFailure
                    val updatedJournalJob = if (jobKey != null && !doneForJournal) {
                        if (unconfirmedOutcome) {
                            uploadJobStore.load(jobKey)
                        } else {
                            uploadJobStore.update(jobKey) { it.copy(attempts = it.attempts + 1) }
                        }
                    } else null
                    val droppingJournal = jobKey != null &&
                        (doneForJournal || (!unconfirmedOutcome && (updatedJournalJob == null || updatedJournalJob.attempts >= UPLOAD_JOB_MAX_ATTEMPTS)))

                    if (!cancelled && incomingId != null && onPartProgress == null && finishedMessageId == null) {
                        val existingPlaceholder = homeIncomingUploadStore.get(incomingId)
                        if (jobKey != null) {
                            if (!droppingJournal) {
                                preservedRetryPath = updatedJournalJob?.sourcePath?.takeIf { it.isNotBlank() } ?: workingFilePath.takeIf { it.isNotBlank() }
                            } else if (!permanentFailure && existingPlaceholder?.retryUri.isNullOrBlank() && workingFilePath.isNotBlank()) {
                                preservedRetryPath = homeIncomingUploadStore.preserveRetryFile(
                                    incomingId,
                                    java.io.File(workingFilePath),
                                    originalFileName,
                                    copyFromJournal = true
                                )
                            }
                        } else if (existingPlaceholder?.retryUri.isNullOrBlank() && workingFilePath.isNotBlank()) {
                            preservedRetryPath = homeIncomingUploadStore.preserveRetryFile(
                                incomingId,
                                java.io.File(workingFilePath),
                                originalFileName
                            )
                        }
                    }
                    // Working copies are never needed again: a later try makes new ones.
                    try {
                        tempEncFile?.let { f ->
                            f.delete()
                            f.parentFile?.takeIf { it.name.startsWith("enc_") }?.delete()
                        }
                        tempStageFile?.let { f ->
                            f.delete()
                            f.parentFile?.takeIf { it.name.startsWith("exact_") }?.delete()
                        }
                        if (finishedMessageId == null) {
                            tempThumbFile?.delete()
                        }
                        // Cleanup split part if requested
                        if (deleteSourceAfter && workingFilePath.isNotBlank() && (finishedMessageId != null || !keepSourceOnFailure)) {
                            val sourceFile = java.io.File(workingFilePath)
                            if (sourceFile.exists()) sourceFile.delete()
                        }
                        if (jobKey != null) {
                            if (droppingJournal) {
                                uploadJobStore.delete(jobKey)
                            }
                            runningUploadJobs.remove(jobKey)
                        } else if (!deleteSourceAfter && workingFilePath.isNotBlank()) {
                            CacheFiles.deleteStagedUploadCopy(context, java.io.File(workingFilePath))
                        }
                    } catch (e: Exception) {
                        Log.e("DriveRepo", "Failed to cleanup temp files", e)
                    }
                    transferRepository.unregisterUploadProgressListener(tempId)
                    transferRepository.releaseUpload(tempId)
                    if (incomingId != null && onPartProgress == null) {
                        if (cancelled) {
                            homeIncomingUploadStore.markCancelled(incomingId, preservedRetryPath)
                        } else if (unconfirmedOutcome) {
                            homeIncomingUploadStore.markUnconfirmed(
                                id = incomingId,
                                statusDetail = context.getString(R.string.incoming_phase_unconfirmed_hint),
                                verifiedAbsent = false,
                                retryFilePath = preservedRetryPath
                            )
                        } else if (finishedMessageId == null) {
                            homeIncomingUploadStore.markFailed(incomingId, failReason ?: context.getString(R.string.incoming_phase_failed), preservedRetryPath)
                        }
                    }
                    reportFinished(finishedMessageId)
                }
            }
        }
        // Secondary guard if user cancelled while enqueueTransfer was executing.
        if (isCancelledNow()) {
            transferRepository.cancelTransfer(tempId)
        }
    }

    private fun makeUploadPreview(uniqueId: String?, fileName: String, source: java.io.File, encrypted: Boolean, isSplitPart: Boolean) {
        if (isSplitPart || uniqueId.isNullOrBlank() || !source.exists()) return
        val kind = PreviewImages.kindOf(FileUtils.getMimeType(fileName), fileName) ?: return
        try {
            if (encrypted) {
                // E-01: Encrypted upload previews are NEVER written as plaintext JPEG to disk.
                sharpPreviewManager.get().storeEncryptedUploadPreview(uniqueId, kind, source)
                return
            }
            val target = PreviewImages.fileFor(context, uniqueId, false)
            if (target.exists()) return
            PreviewImages.write(kind, source, target)
        } catch (_: Throwable) {
            // A preview is never worth failing an upload for: the grid makes one later.
        }
    }

    /**
     * Waits for the end of a message send. The success or failure update can be missed (for
     * example while Telegram restarts), so the temporary message is checked every 30 s: a failed
     * send ends the wait, and a message that is gone is looked up as sent (so one lost update can
     * never hold up the files queued after this one). Since 3.15.0 a send whose file moved no byte
     * for [UPLOAD_STALL_MS] while Telegram was connected ends as [SendOutcome.Stalled], and
     * [cancel] ends it at once.
     */
    private suspend fun awaitSendOutcome(
        chatId: Long,
        temporaryId: Long,
        deferred: kotlinx.coroutines.CompletableDeferred<TdApi.Message?>,
        fileId: Int = 0,
        cancel: kotlinx.coroutines.Deferred<Unit>? = null,
        slot: String = accountDatabaseManager.activeSlotId.value.ifBlank { "default" },
        pollIntervalMs: Long = 30_000L,
        skipFolderRefreshOnMiss: Boolean = false,
        onSlowWait: ((Boolean) -> Unit)? = null,
        reconcileContext: HomeReconcileContext? = null
    ): SendOutcome {
        fun ended(message: TdApi.Message?): SendOutcome =
            if (message != null) SendOutcome.Sent(message) else SendOutcome.Failed(failedSendErrors.remove(SendKey(slot, chatId, temporaryId)))
        val normSlot = slot.ifBlank { "default" }
        val startedAt = System.currentTimeMillis()
        var lastCheck = startedAt
        var lastTick = startedAt
        var lastBytes = if (fileId != 0) liveFileUploadBytes[normSlot to fileId]?.first ?: 0L else 0L
        var quietMs = 0L
        var slowNotified = false
        try {
            while (true) {
                if (cancel?.isCompleted == true) return SendOutcome.Cancelled
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                kotlinx.coroutines.selects.select<Unit> {
                    deferred.onAwait { }
                    if (cancel != null) {
                        cancel.onAwait { }
                    }
                    onTimeout(HomeUploadPipeline.CANCEL_POLL_INTERVAL_MS) { }
                }
                if (cancel?.isCompleted == true) return SendOutcome.Cancelled
                if (deferred.isCompleted) return ended(deferred.await())
                if (temporaryId != 0L) {
                    completedMessageSends.remove(SendKey(slot, chatId, temporaryId))?.let {
                        pendingMessageSends.remove(SendKey(slot, chatId, temporaryId))
                        return SendOutcome.Sent(it)
                    }
                    if (failedMessageSends.remove(SendKey(slot, chatId, temporaryId)) == true) {
                        pendingMessageSends.remove(SendKey(slot, chatId, temporaryId))
                        return SendOutcome.Failed(failedSendErrors.remove(SendKey(slot, chatId, temporaryId)))
                    }
                }
                if (cancel?.isCompleted == true) return SendOutcome.Cancelled
                val now = System.currentTimeMillis()
                if (!slowNotified && onSlowWait != null && now - startedAt >= 6_000L) {
                    slowNotified = true
                    onSlowWait.invoke(true)
                }
                val live = if (fileId != 0) liveFileUploadBytes[normSlot to fileId] else null
                val bytes = live?.first ?: lastBytes
                if (bytes != lastBytes) {
                    lastBytes = bytes
                    quietMs = 0L
                } else if (tdConnectionReady) {
                    quietMs += now - lastTick
                }
                lastTick = now
                // All bytes are up: Telegram may still need a little time to make the message.
                val allSent = live != null && live.second > 0L && live.first >= live.second
                val limit = if (allSent) UPLOAD_STALL_MS * 2 else UPLOAD_STALL_MS
                // Only a send whose bytes can be watched (or that never got a message id) can stall.
                if ((fileId != 0 || temporaryId == 0L) && quietMs >= limit) {
                    Log.w("DriveRepo", "Send of $temporaryId made no progress for ${quietMs / 1000} s")
                    return SendOutcome.Stalled
                }
                if (temporaryId == 0L || now - lastCheck < pollIntervalMs) continue
                lastCheck = now
                when (val check = kotlinx.coroutines.withTimeoutOrNull(20_000L) { sendForAccount(normSlot, TdApi.GetMessage(chatId, temporaryId)) }) {
                    is TdApi.Message -> {
                        val state = check.sendingState
                        if (state == null) {
                            pendingMessageSends.remove(SendKey(slot, chatId, temporaryId))
                            completedMessageSends.remove(SendKey(slot, chatId, temporaryId))
                            return SendOutcome.Sent(check)
                        }
                        if (state is TdApi.MessageSendingStateFailed) {
                            pendingMessageSends.remove(SendKey(slot, chatId, temporaryId))
                            failedSendErrors.remove(SendKey(slot, chatId, temporaryId))
                            val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(
                                state.error?.code ?: 0,
                                state.error?.message,
                                state.retryAfter
                            )
                            val effectiveError = if (
                                retrySec != null &&
                                com.awd.teledrive.core.TdErrors.retryAfterSec(state.error?.code ?: 0, state.error?.message) == null
                            ) {
                                TdApi.Error(429, "Too Many Requests: retry after $retrySec")
                            } else {
                                state.error
                            }
                            return SendOutcome.Failed(effectiveError)
                        }
                        if (fileId != 0) {
                            val pendingFile = when (val c = check.content) {
                                is TdApi.MessageDocument -> c.document?.document
                                is TdApi.MessagePhoto -> c.photo?.sizes?.lastOrNull { it != null }?.photo
                                is TdApi.MessageVideo -> c.video?.video
                                is TdApi.MessageAudio -> c.audio?.audio
                                is TdApi.MessageAnimation -> c.animation?.animation
                                else -> null
                            }
                            if (pendingFile != null) {
                                val polledUp = pendingFile.remote?.uploadedSize ?: 0L
                                val polledTotal = maxOf(pendingFile.expectedSize, pendingFile.size)
                                if (polledUp > lastBytes) {
                                    liveFileUploadBytes[normSlot to fileId] = polledUp to polledTotal
                                    lastBytes = polledUp
                                    quietMs = 0L
                                }
                                if (!pendingFile.remote?.uniqueId.isNullOrEmpty()) {
                                    liveFileUploadUniqueIds[normSlot to fileId] = pendingFile.remote.uniqueId
                                }
                            }
                        }
                    }
                    is TdApi.Error -> {
                        val isNotFound = check.code == 404 ||
                            check.message.orEmpty().contains("not found", ignoreCase = true) ||
                            check.message.orEmpty().contains("MESSAGE_ID_INVALID", ignoreCase = true)
                        if (!isNotFound) continue
                        if (cancel?.isCompleted == true) return SendOutcome.Cancelled

                        // T-UPLOAD-03: Opt-in Home upload reconciliation branch (Move/Copy passes reconcileContext == null
                        // and remains 100% untouched below).
                        if (reconcileContext != null) {
                            val enterMs = System.currentTimeMillis()
                            val sendKey = SendKey(slot, chatId, temporaryId)
                            val hasUid = fileId != 0 && !liveFileUploadUniqueIds[normSlot to fileId].isNullOrBlank()
                            UploadLifecycleLogger.send404Enter(
                                key = reconcileContext.diagKey,
                                sinceSendMs = enterMs - startedAt,
                                allBytesSent = allSent,
                                hasUniqueId = hasUid
                            )
                            reconcileContext.onConfirming()
                            var attempts = 0
                            for (stepDelayMs in HomeUploadReconcile.RECONCILE_DELAYS_MS) {
                                // Wait stepDelayMs of connected time (pausing countdown while offline), waking immediately on deferred/cancel.
                                var remainingMs = stepDelayMs
                                while (remainingMs > 0L) {
                                    val sliceMs = minOf(remainingMs, 1_000L)
                                    val tickStart = System.currentTimeMillis()
                                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                                    kotlinx.coroutines.selects.select<Unit> {
                                        deferred.onAwait { }
                                        if (cancel != null) {
                                            cancel.onAwait { }
                                        }
                                        onTimeout(sliceMs) { }
                                    }
                                    if (cancel?.isCompleted == true) return SendOutcome.Cancelled
                                    if (deferred.isCompleted) return ended(deferred.await())
                                    completedMessageSends.remove(sendKey)?.let {
                                        pendingMessageSends.remove(sendKey)
                                        UploadLifecycleLogger.reconcileHit(
                                            key = reconcileContext.diagKey,
                                            source = "deferred",
                                            matchKind = "update_succeed",
                                            pages = 0,
                                            elapsedMs = System.currentTimeMillis() - enterMs
                                        )
                                        return SendOutcome.Sent(it)
                                    }
                                    if (failedMessageSends.remove(sendKey) == true) {
                                        pendingMessageSends.remove(sendKey)
                                        return SendOutcome.Failed(failedSendErrors.remove(sendKey))
                                    }
                                    if (tdConnectionReady) {
                                        remainingMs -= (System.currentTimeMillis() - tickStart).coerceAtLeast(1L)
                                    } else if (System.currentTimeMillis() - enterMs >= 5 * 60_000L) {
                                        // Hard wall-clock cap (5 min) if device stays offline indefinitely.
                                        remainingMs = 0L
                                        break
                                    }
                                }
                                attempts++
                                UploadLifecycleLogger.reconcileAttempt(reconcileContext.diagKey, attempts, tdConnectionReady)
                                when (val probe = reconcileUploadMessage(reconcileContext.targetProvider())) {
                                    is ReconcileProbeResult.Found -> {
                                        pendingMessageSends.remove(sendKey)
                                        completedMessageSends.remove(sendKey)
                                        UploadLifecycleLogger.reconcileHit(
                                            key = reconcileContext.diagKey,
                                            source = probe.source,
                                            matchKind = probe.confidence.name.lowercase(),
                                            pages = probe.pagesScanned,
                                            elapsedMs = System.currentTimeMillis() - enterMs
                                        )
                                        return SendOutcome.Sent(probe.message)
                                    }
                                    is ReconcileProbeResult.NotFound,
                                    is ReconcileProbeResult.Unreachable -> Unit
                                }
                            }
                            pendingMessageSends.remove(sendKey)
                            UploadLifecycleLogger.reconcileMiss(
                                key = reconcileContext.diagKey,
                                reason = if (tdConnectionReady) "timeout_unconfirmed" else "offline_unconfirmed",
                                attempts = attempts,
                                elapsedMs = System.currentTimeMillis() - enterMs
                            )
                            return SendOutcome.Uncertain(temporaryId)
                        }

                        // Frozen non-Home path (Move/Copy, split parts): unchanged D-02 behavior.
                        // D-02: A 404 on a temporary message ID frequently means TDLib just replaced
                        // it with the final server ID (or the user cancelled & deleted the temp message).
                        // Wake immediately on cancel so cancel never waits 12s or emits a spurious 404 Failed row.
                        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                        kotlinx.coroutines.selects.select<Unit> {
                            deferred.onAwait { }
                            if (cancel != null) {
                                cancel.onAwait { }
                            }
                            onTimeout(12_000L) { }
                        }
                        if (cancel?.isCompleted == true) return SendOutcome.Cancelled
                        if (deferred.isCompleted) return ended(deferred.await())
                        val sendKey = SendKey(slot, chatId, temporaryId)
                        completedMessageSends.remove(sendKey)?.let {
                            pendingMessageSends.remove(sendKey)
                            return SendOutcome.Sent(it)
                        }
                        if (failedMessageSends.remove(sendKey) == true) {
                            pendingMessageSends.remove(sendKey)
                            return SendOutcome.Failed(failedSendErrors.remove(sendKey))
                        }
                        pendingMessageSends.remove(sendKey)
                        Log.w("DriveRepo", "Send result of $temporaryId was missed (404 not-yet-committed); skipRefresh=$skipFolderRefreshOnMiss")
                        if (!skipFolderRefreshOnMiss) {
                            // Many sends (a Move/Copy batch) can miss their result at once: read the folder again
                            // at most once a minute, not once per file (each read also scans every chat).
                            val nowRefresh = System.currentTimeMillis()
                            val lastRefresh = missedSendRefreshAtMs[chatId] ?: 0L
                            if (nowRefresh - lastRefresh >= 60_000L) {
                                missedSendRefreshAtMs[chatId] = nowRefresh
                                fetchFiles(if (chatId == savedMessagesChatId) null else chatId, forceRefresh = true)
                            }
                        }
                        return SendOutcome.Failed(TdApi.Error(404, "Message send state uncertain after temporary ID disappeared"))
                    }
                    else -> Unit
                }
            }
        } finally {
            if (slowNotified) {
                onSlowWait?.invoke(false)
            }
        }
    }

    private fun recordConfirmedMessageId(slot: String, chatId: Long, messageId: Long) {
        if (chatId == 0L || messageId <= 0L) return
        val key = slot.ifBlank { "default" } to chatId
        maxConfirmedMsgIdByChat.merge(key, messageId) { old, incoming -> maxOf(old, incoming) }
    }

    private suspend fun capturePreSendMaxConfirmedMsgId(slot: String, chatId: Long): Long {
        if (chatId == 0L) return 0L
        val normSlot = slot.ifBlank { "default" }
        val key = normSlot to chatId
        val cached = maxConfirmedMsgIdByChat[key]
        if (cached != null && cached > 0L) return cached
        val fromDb = if (normSlot == activeSlot()) {
            runCatching {
                driveDao.getAllItemsSync()
                    .asSequence()
                    .filter { !it.isFolder && it.parentChatId == chatId && it.id > 0L }
                    .maxOfOrNull { it.id } ?: 0L
            }.getOrDefault(0L)
        } else 0L
        if (fromDb > 0L) {
            recordConfirmedMessageId(normSlot, chatId, fromDb)
        }
        return maxConfirmedMsgIdByChat[key] ?: fromDb
    }

    private fun buildReconcileTargetFromIncoming(item: HomeIncomingUpload, savedJob: UploadJob?): HomeUploadReconcile.Target {
        val normSlot = IncomingUploadMatcher.normalizeSlot(item.slot)
        val resolvedChatId = if (item.targetChatId != 0L) item.targetChatId else (savedJob?.chatId ?: savedMessagesChatId)
        val expectedCaption = item.expectedCaption?.takeIf { it.isNotBlank() }
            ?: savedJob?.sentCaption?.takeIf { it.isNotBlank() }
        val expectedBytes = when {
            item.sentByteSize > 0L -> item.sentByteSize
            (savedJob?.sentByteSize ?: 0L) > 0L -> savedJob!!.sentByteSize
            item.totalSize > 0L -> item.totalSize
            else -> savedJob?.size ?: 0L
        }
        val startedMs = when {
            item.attemptStartedAtMs > 0L -> item.attemptStartedAtMs
            (savedJob?.sentAt ?: 0L) > 0L -> savedJob!!.sentAt
            else -> item.createdAt
        }
        return HomeUploadReconcile.Target(
            chatId = resolvedChatId,
            slot = normSlot,
            virtualFolderId = IncomingUploadMatcher.normalizeVirtualFolder(item.targetVirtualFolderId),
            fileName = item.fileName,
            expectedCaption = expectedCaption,
            expectedByteSize = expectedBytes,
            isEncrypted = item.encrypted || (savedJob?.encrypt == true),
            remoteUniqueId = item.remoteUniqueId?.takeIf { it.isNotBlank() } ?: savedJob?.remoteUniqueId,
            attemptStartedAtMs = startedMs,
            preSendMaxConfirmedMsgId = maxOf(item.preSendMaxConfirmedMsgId, savedJob?.preSendMaxConfirmedMsgId ?: 0L)
        )
    }

    /**
     * Checks Room (`driveDao`) and then Telegram chat history (`GetChatHistory` up to
     * [HomeUploadReconcile.HISTORY_MAX_PAGES] sparse pages) to verify whether [target] already landed.
     */
    private suspend fun reconcileUploadMessage(target: HomeUploadReconcile.Target): ReconcileProbeResult {
        if (target.chatId == 0L) return ReconcileProbeResult.Unreachable
        val normSlot = target.slot.ifBlank { "default" }

        // 1. Fast local Room check first (catches files synced by late UpdateMessageSendSucceeded or fetchFiles).
        if (normSlot == activeSlot()) {
            val roomCandidates = runCatching {
                driveDao.getAllItemsSync()
                    .asSequence()
                    .filter { !it.isFolder && it.parentChatId == target.chatId && it.id > 0L }
                    .map { e ->
                        HomeUploadReconcile.Candidate(
                            messageId = e.id,
                            chatId = e.parentChatId,
                            isConfirmed = true,
                            dateSec = 0L, // Room entity stores original EXIF timestamp, not Telegram server send date.
                            caption = null,
                            fileName = e.name,
                            virtualFolderId = e.virtualParentId,
                            byteSize = e.size,
                            remoteUniqueId = e.remoteUniqueId?.takeIf { it.isNotBlank() },
                            isEncrypted = e.isEncrypted
                        )
                    }
                    .toList()
            }.getOrDefault(emptyList())
            val roomMatch = HomeUploadReconcile.findBestMatch(target, roomCandidates)
            if (roomMatch != null) {
                val fetched = withTimeoutOrNull(15_000L) {
                    sendForAccount(normSlot, TdApi.GetMessage(target.chatId, roomMatch.candidate.messageId))
                } as? TdApi.Message
                if (fetched != null && fetched.sendingState == null) {
                    return ReconcileProbeResult.Found(fetched, "room", roomMatch.confidence, pagesScanned = 0)
                }
            }
        }

        // 2. Direct Telegram chat history scan (handles sparse TDLib pagination cleanly).
        val cutoffSec = HomeUploadReconcile.cutoffDateSec(target)
        val historyCandidates = ArrayList<HomeUploadReconcile.Candidate>()
        val msgById = HashMap<Long, TdApi.Message>()
        var fromId = 0L
        var pagesScanned = 0
        var totalScanned = 0
        for (page in 0 until HomeUploadReconcile.HISTORY_MAX_PAGES) {
            val res = withTimeoutOrNull(25_000L) {
                sendForAccount(normSlot, TdApi.GetChatHistory(target.chatId, fromId, 0, 100, false))
            } as? TdApi.Messages ?: return if (page == 0) ReconcileProbeResult.Unreachable else ReconcileProbeResult.NotFound(pagesScanned)
            pagesScanned++
            val msgs = res.messages.orEmpty().filterNotNull()
            if (msgs.isEmpty()) break
            for (m in msgs) {
                totalScanned++
                if (m.sendingState == null) {
                    recordConfirmedMessageId(normSlot, m.chatId, m.id)
                }
                val tdFile = tdFileOf(m)
                val byteSize = tdFile?.let { HomeUploadReconcile.effectiveTelegramFileSize(it.size, it.expectedSize) } ?: 0L
                val docName = (m.content as? TdApi.MessageDocument)?.document?.fileName
                    ?: (m.content as? TdApi.MessageVideo)?.video?.fileName
                    ?: (m.content as? TdApi.MessageAudio)?.audio?.fileName
                val caption = messageCaptionText(m)
                val vfIdFromCaption = caption?.let { Regex("\\[VF:([^\\]]+)\\]").find(it)?.groupValues?.getOrNull(1) }
                val encryptedFromCaption = caption?.contains("[ENC]") == true
                msgById[m.id] = m
                historyCandidates.add(
                    HomeUploadReconcile.Candidate(
                        messageId = m.id,
                        chatId = m.chatId,
                        isConfirmed = m.sendingState == null,
                        isFailed = m.sendingState is TdApi.MessageSendingStateFailed,
                        dateSec = m.date.toLong(),
                        caption = caption,
                        fileName = docName,
                        virtualFolderId = vfIdFromCaption,
                        byteSize = byteSize,
                        remoteUniqueId = tdFile?.remote?.uniqueId?.takeIf { it.isNotBlank() },
                        isEncrypted = encryptedFromCaption
                    )
                )
            }
            val earlyMatch = HomeUploadReconcile.findBestMatch(target, historyCandidates)
            if (earlyMatch != null) {
                val matchedMsg = msgById[earlyMatch.candidate.messageId]
                if (matchedMsg != null) {
                    return ReconcileProbeResult.Found(matchedMsg, "history", earlyMatch.confidence, pagesScanned)
                }
            }
            val oldest = msgs.last()
            if (target.preSendMaxConfirmedMsgId > 0L && oldest.id <= target.preSendMaxConfirmedMsgId) break
            if (cutoffSec > 0L && oldest.date.toLong() < cutoffSec) break
            if (totalScanned >= HomeUploadReconcile.HISTORY_TARGET_SCAN_COUNT && page >= 4) break
            if (oldest.id == fromId) break
            fromId = oldest.id
        }
        return ReconcileProbeResult.NotFound(pagesScanned)
    }

    private suspend fun persistConfirmedSinglePartEntity(
        sentMsg: TdApi.Message,
        originalFileName: String,
        sourceDiskFile: java.io.File,
        workingFilePath: String,
        resolvedVfId: String,
        resolvedOrigTs: Long,
        isSecure: Boolean,
        deleteSourceAfter: Boolean,
        generatedThumbPath: String?,
        workingCopy: Boolean
    ) {
        val exactOriginalSize = if (!isSecure && sourceDiskFile.exists()) sourceDiskFile.length() else null
        val mapped = mapMessageToEntity(sentMsg.chatId, sentMsg) ?: return
        if (sourceDiskFile.length() > 0L) {
            makeUploadPreview(mapped.remoteUniqueId, originalFileName, java.io.File(workingFilePath), isSecure, deleteSourceAfter)
        }
        saveLocalFileMetadataBatch(sentMsg.id, sentMsg.chatId, originalFileName, resolvedVfId, resolvedOrigTs)
        driveDao.insertItemsPreservingStarred(
            listOf(
                mapped.copy(
                    name = originalFileName,
                    size = exactOriginalSize ?: mapped.size,
                    virtualParentId = resolvedVfId,
                    isEncrypted = isSecure,
                    createdAt = resolvedOrigTs,
                    thumbnailPath = mapped.thumbnailPath ?: generatedThumbPath,
                    localPath = if (workingCopy) null else mapped.localPath
                )
            )
        )
    }

    private suspend fun persistReconciledUpload(item: HomeIncomingUpload, savedJob: UploadJob?, msg: TdApi.Message) {
        recordConfirmedMessageId(item.slot, msg.chatId, msg.id)
        val resolvedVfId = IncomingUploadMatcher.normalizeVirtualFolder(item.targetVirtualFolderId)
        val resolvedOrigTs = (savedJob?.originalTimestampMillis?.takeIf { it > 0L }) ?: item.createdAt
        val mapped = mapMessageToEntity(msg.chatId, msg) ?: return
        saveLocalFileMetadataBatch(msg.id, msg.chatId, item.fileName, resolvedVfId, resolvedOrigTs)
        driveDao.insertItemsPreservingStarred(
            listOf(
                mapped.copy(
                    name = item.fileName,
                    size = if (!item.encrypted && item.totalSize > 0L) item.totalSize else mapped.size,
                    virtualParentId = resolvedVfId,
                    isEncrypted = item.encrypted || mapped.isEncrypted,
                    createdAt = resolvedOrigTs,
                    thumbnailPath = mapped.thumbnailPath ?: item.localThumbPath
                )
            )
        )
        if (msg.chatId == savedMessagesChatId && savedMessagesChatId != 0L && mapped.splitGroupId == null && !mapped.isFolder) {
            var mappingChanged = false
            synchronized(manifestLock) {
                if (currentManifest.fileMappings[msg.id.toString()] != resolvedVfId) {
                    val updatedMappings = currentManifest.fileMappings.toMutableMap()
                    updatedMappings[msg.id.toString()] = resolvedVfId
                    currentManifest = currentManifest.copy(fileMappings = updatedMappings)
                    mappingChanged = true
                }
            }
            if (mappingChanged) scheduleSaveLocalManifest()
        }
    }

    private fun sendFileMetadata(messageId: Long, fileName: String, virtualFolderId: String?, isEncrypted: Boolean, originalTimestamp: Long = 0L) {
        val meta = FileMetadata(messageId, fileName, virtualFolderId, isEncrypted, originalTimestamp)
        val text = "$FILE_META_PREFIX\n\n${json.encodeToString(meta)}"
        telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
            if (result is TdApi.Message) {
                synchronized(manifestLock) {
                    val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
                    updatedFileMetaIds[messageId.toString()] = result.id
                    currentManifest = currentManifest.copy(fileMetadataIds = updatedFileMetaIds)
                    saveLocalManifest()
                }
            }
        }
    }

    private fun sendSplitMasterMetadata(
        groupId: String,
        name: String,
        size: Long,
        mime: String,
        parts: Int,
        vfId: String?,
        enc: Boolean,
        ids: List<Long>,
        originalTimestamp: Long = 0L,
        chatId: Long = 0L,
        sha256: String = ""
    ) {
        val master = SplitFileMaster(
            groupId = groupId,
            originalName = name,
            totalSize = size,
            mimeType = mime,
            totalParts = parts,
            virtualFolderId = vfId,
            isEncrypted = enc,
            partMessageIds = ids,
            originalTimestamp = originalTimestamp,
            chatId = chatId,
            sha256 = sha256
        )
        val text = "$FILE_META_PREFIX\n\n${json.encodeToString(master)}"
        val slot = activeSlot()
        telegramClient.sendToSlot(slot, TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
            val finalMaster = if (result is TdApi.Message) master.copy(metadataMessageId = result.id) else master
            synchronized(manifestLock) {
                val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
                updatedMasters[groupId] = finalMaster
                currentManifest = currentManifest.copy(splitFileMasters = updatedMasters)
                saveLocalManifest()
            }
            saveCloudManifest(localAlreadySaved = true)
            _manifestVersion.value = _manifestVersion.value + 1
            _folderColorVersion.value = System.currentTimeMillis()
        }
    }

    private fun generatePreviewThumbnail(sourcePath: String, mimeType: String): Triple<String, Int, Int>? {
        return try {
            val sourceFile = java.io.File(sourcePath)
            if (!sourceFile.isFile || sourceFile.length() == 0L) return null
            val thumbsDir = java.io.File(context.cacheDir, "thumbs").apply { mkdirs() }
            val rawBitmap: android.graphics.Bitmap? = when {
                mimeType.startsWith("image/") -> {
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(sourcePath, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
                    else {
                        var sampleSize = 1
                        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                        while (maxDim / sampleSize > 640) {
                            sampleSize *= 2
                        }
                        val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sampleSize }
                        // Phone cameras store most photos sideways plus an EXIF rotation flag:
                        // apply it, or the cloud preview shows the picture lying on its side.
                        android.graphics.BitmapFactory.decodeFile(sourcePath, decodeOpts)?.let {
                            com.awd.teledrive.gallery.GalleryMetadata.rotateByExif(it, java.io.File(sourcePath))
                        }
                    }
                }
                mimeType.startsWith("video/") -> {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(sourcePath)
                        retriever.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                    } finally {
                        try { retriever.release() } catch (_: Exception) {}
                    }
                }
                else -> null
            }
            val bitmap: android.graphics.Bitmap = rawBitmap ?: return null

            val maxSide = 320
            val w = bitmap.width
            val h = bitmap.height
            val scale = minOf(maxSide.toFloat() / w.toFloat(), maxSide.toFloat() / h.toFloat(), 1f)
            val targetW = (w * scale).toInt().coerceAtLeast(1)
            val targetH = (h * scale).toInt().coerceAtLeast(1)
            val scaled: android.graphics.Bitmap = if (targetW != w || targetH != h) {
                android.graphics.Bitmap.createScaledBitmap(bitmap, targetW, targetH, true).also {
                    if (it != bitmap) bitmap.recycle()
                }
            } else bitmap

            val outFile = java.io.File(thumbsDir, "thumb_${System.nanoTime()}.jpg")
            java.io.FileOutputStream(outFile).use { out ->
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
            }
            scaled.recycle()
            Triple(outFile.absolutePath, targetW, targetH)
        } catch (e: Exception) {
            Log.e("DriveRepo", "Failed to generate preview thumbnail: ${e.message}")
            null
        }
    }

    fun downloadFile(messageId: Long, chatId: Long, fileName: String) {
        scope.launch {
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val result = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, TdApi.GetMessage(chatId, messageId)) }
            if (result !is TdApi.Message) {
                // Deleted in Telegram, no access, or no answer: say so instead of doing nothing.
                reportDownloadFailed(fileName, (result as? TdApi.Error)?.message ?: context.getString(R.string.download_unavailable))
                return@launch
            }
            val tdFile = when (val content = result.content) {
                is TdApi.MessageDocument -> content.document.document
                is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
                is TdApi.MessageVideo -> content.video.video
                is TdApi.MessageAudio -> content.audio.audio
                else -> null
            }
            if (tdFile == null || tdFile.id == 0) {
                reportDownloadFailed(fileName, context.getString(R.string.download_unavailable))
                return@launch
            }
            val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
            val caption = messageCaptionText(result)
            val split = caption?.let { parseSplitMetadata(it) }?.takeIf { it.totalParts > 1 }
            val entity = runCatching { slotDao.getItemById(messageId, chatId) }.getOrNull()
            val encrypted = entity?.isEncrypted == true || caption?.contains("[ENC]") == true
            val isEmptyZero = !encrypted && split == null && (
                SplitCaption.isEmptyZeroCaption(caption) ||
                    (entity?.size == 0L && (tdFile.expectedSize <= 1L && tdFile.size <= 1L))
                )
            if (isEmptyZero) {
                val saved = transferRepository.saveToPublicDownloadsFrom(fileName, entity?.createdAt ?: 0L) {
                    // Exact 0-byte file: strip the 1-byte Telegram upload placeholder.
                }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    Toast.makeText(context, if (saved) R.string.save_success else R.string.save_file_error, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            if (split != null || encrypted) {
                // Split files are joined from all their parts and encrypted files are decrypted before
                // they are saved (before, only part 1 or the still-encrypted bytes were saved).
                enqueueSpecialDownload(slot, chatId, messageId, result, split, encrypted, fileName, entity?.createdAt ?: 0L)
                return@launch
            }

            val fileId = tdFile.id
            val remoteUniqueId = tdFile.remote.uniqueId
            val expectedSize = if (tdFile.expectedSize > 0L) tdFile.expectedSize else tdFile.size
            val existingLocalPath = tdFile.local.path
            if (tdFile.local.isDownloadingCompleted && existingLocalPath.isNotEmpty() && java.io.File(existingLocalPath).exists()) {
                slotDao.updateLocalPathByUniqueId(remoteUniqueId, existingLocalPath)
                val saved = transferRepository.saveToPublicDownloads(existingLocalPath, fileName)
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    Toast.makeText(context, if (saved) R.string.save_success else R.string.save_file_error, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            startTransferService()
            val queueKey = remoteUniqueId.ifEmpty { "dl_${messageId}_$fileId" }
            transferRepository.enqueueTransfer(
                fileId = fileId,
                remoteUniqueId = queueKey,
                fileName = fileName,
                isDownload = true,
                totalSize = expectedSize,
                localPath = null,
                slot = slot
            ) {
                // D-03: Always dispatch download to the captured slot, never whatever slot is active later.
                userRequestedFileIds.add(fileId)
                telegramClient.sendToSlot(slot, TdApi.DownloadFile(fileId, 16, 0, 0, false))
                transferRepository.waitForCompletion(queueKey)
            }
        }
    }

    /**
     * Enqueues a batch of files for download in one atomic Room + queue transaction so the
     * in-app Download banner appears immediately with exact `0 / N` count and total size.
     * Each file lazily resolves its TDLib message only when its turn starts in the sequential queue.
     */
    fun downloadFiles(files: List<DriveItem.File>) {
        if (files.isEmpty()) return
        if (files.size == 1) {
            val single = files.first()
            downloadFile(single.id, single.parentChatId, single.name)
            return
        }
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val batchStartedAt = System.currentTimeMillis()
        startTransferService()

        val entries = files.map { file ->
            val chatId = if (file.parentChatId != 0L) file.parentChatId else savedMessagesChatId
            val key = "dlb_${chatId}_${file.id}"
            val cancelSignal = transferRepository.cancelSignal(key)
            TransferRepository.BatchDownloadEntry(
                key = key,
                fileName = file.name,
                totalSize = file.size.coerceAtLeast(0L),
                onDropped = { transferRepository.releaseUpload(key) },
                block = {
                    if (cancelSignal.isCompleted || transferRepository.wasDownloadCancelledByUser(key, batchStartedAt)) {
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.CANCELLED)
                        return@BatchDownloadEntry
                    }

                    val result = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                        sendForAccount(slot, TdApi.GetMessage(chatId, file.id))
                    }
                    if (cancelSignal.isCompleted || transferRepository.wasDownloadCancelledByUser(key, batchStartedAt)) {
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.CANCELLED)
                        return@BatchDownloadEntry
                    }
                    if (result !is TdApi.Message) {
                        transferRepository.releaseUpload(key)
                        val reason = (result as? TdApi.Error)?.message ?: context.getString(R.string.download_unavailable)
                        transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.FAILED + ": " + reason)
                        return@BatchDownloadEntry
                    }

                    val tdFile = tdFileOf(result)
                    if (tdFile == null || tdFile.id == 0) {
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(
                            key,
                            0f,
                            TransferRepository.Status.FAILED + ": " + context.getString(R.string.download_unavailable)
                        )
                        return@BatchDownloadEntry
                    }

                    val caption = messageCaptionText(result)
                    val split = caption?.let { parseSplitMetadata(it) }?.takeIf { it.totalParts > 1 }
                    val encrypted = file.isEncrypted || caption?.contains("[ENC]") == true
                    val isEmptyZero = !encrypted && split == null && (
                        SplitCaption.isEmptyZeroCaption(caption) ||
                            (file.size == 0L && tdFile.expectedSize <= 1L && tdFile.size <= 1L)
                        )
                    if (isEmptyZero) {
                        val saved = transferRepository.saveToPublicDownloadsFrom(file.name, file.createdAt) {
                            // Exact 0-byte file: strip the 1-byte Telegram upload placeholder.
                        }
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(
                            key,
                            if (saved) 1f else 0f,
                            if (saved) TransferRepository.Status.COMPLETED else TransferRepository.Status.FAILED
                        )
                        return@BatchDownloadEntry
                    }

                    if (split != null || encrypted) {
                        var cancelled = false
                        val reason = try {
                            if (cancelSignal.isCompleted) throw UploadCancelled()
                            downloadSpecialFile(slot, chatId, result, split, encrypted, file.name, file.createdAt, key, cancelSignal)
                        } catch (_: UploadCancelled) {
                            cancelled = true
                            null
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("DriveRepo", "Batch download of ${file.name} failed", e)
                            e.message ?: "error"
                        } finally {
                            transferRepository.releaseUpload(key)
                        }
                        when {
                            cancelled -> transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.CANCELLED)
                            reason == null -> transferRepository.updateTransferManual(key, 1f, TransferRepository.Status.COMPLETED)
                            else -> transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.FAILED + ": " + reason)
                        }
                        return@BatchDownloadEntry
                    }

                    val fileId = tdFile.id
                    val remoteUniqueId = tdFile.remote.uniqueId
                    val expectedSize = if (tdFile.expectedSize > 0L) tdFile.expectedSize else tdFile.size
                    val existingLocalPath = tdFile.local.path
                    if (tdFile.local.isDownloadingCompleted && existingLocalPath.isNotEmpty() && java.io.File(existingLocalPath).exists()) {
                        if (remoteUniqueId.isNotEmpty()) {
                            accountDatabaseManager.getDatabase(slot).driveDao().updateLocalPathByUniqueId(remoteUniqueId, existingLocalPath)
                        }
                        val saved = transferRepository.saveToPublicDownloads(existingLocalPath, file.name, file.createdAt)
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(
                            key,
                            if (saved) 1f else 0f,
                            if (saved) TransferRepository.Status.COMPLETED else TransferRepository.Status.FAILED
                        )
                        return@BatchDownloadEntry
                    }

                    val effectiveKey = transferRepository.bindActiveDownload(key, remoteUniqueId.ifEmpty { key }, fileId, expectedSize)
                    if (cancelSignal.isCompleted || transferRepository.wasDownloadCancelledByUser(effectiveKey, batchStartedAt)) {
                        transferRepository.releaseUpload(key)
                        transferRepository.updateTransferManual(effectiveKey, 0f, TransferRepository.Status.CANCELLED)
                        return@BatchDownloadEntry
                    }
                    try {
                        userRequestedFileIds.add(fileId)
                        transferRepository.registerActiveDownload(key, slot, fileId)
                        telegramClient.sendToSlot(slot, TdApi.DownloadFile(fileId, 16, 0, 0, false))
                        transferRepository.waitForCompletion(effectiveKey)
                    } finally {
                        transferRepository.clearActiveDownload(key)
                        transferRepository.releaseUpload(key)
                    }
                }
            )
        }
        transferRepository.enqueueDownloadsBatch(entries, slot = slot)
    }

    private fun messageCaptionText(message: TdApi.Message): String? = when (val c = message.content) {
        is TdApi.MessageDocument -> c.caption?.text
        is TdApi.MessageVideo -> c.caption?.text
        is TdApi.MessagePhoto -> c.caption?.text
        is TdApi.MessageAudio -> c.caption?.text
        is TdApi.MessageAnimation -> c.caption?.text
        else -> null
    }

    private fun tdFileOf(message: TdApi.Message): TdApi.File? = when (val c = message.content) {
        is TdApi.MessageDocument -> c.document.document
        is TdApi.MessagePhoto -> c.photo.sizes.lastOrNull()?.photo
        is TdApi.MessageVideo -> c.video.video
        is TdApi.MessageAudio -> c.audio.audio
        else -> null
    }

    private suspend fun reportDownloadFailed(fileName: String, reason: String) {
        transferRepository.addTransfer(
            0, "dl_failed_" + System.nanoTime(), fileName, true,
            status = TransferRepository.Status.FAILED + ": " + reason
        )
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            Toast.makeText(context, context.getString(R.string.save_file_error) + ": " + reason, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Downloads a split and/or encrypted file and saves the real file: every part in order, each
     * decrypted when needed, streamed into the Downloads entry, and the size checked before the file
     * is published. A broken or incomplete result is removed again, never shown as a finished file.
     */
    private fun enqueueSpecialDownload(
        slot: String, chatId: Long, messageId: Long, head: TdApi.Message, split: SplitMetadata?,
        encrypted: Boolean, fileName: String, createdAt: Long
    ) {
        startTransferService()
        // Not a Telegram unique id: TDLib's own file updates never match this row, so the part files
        // are never copied to Downloads as they are.
        val key = "dlx_${chatId}_$messageId"
        val headFile = tdFileOf(head)
        val roughTotal = (split?.let { currentManifest.splitFileMasters[it.groupId]?.totalSize?.takeIf { s -> s > 0L } })
            ?: ((headFile?.let { if (it.expectedSize > 0L) it.expectedSize else it.size } ?: 0L) * (split?.totalParts ?: 1))
        val cancelSignal = transferRepository.freshCancelSignal(key)
        transferRepository.enqueueTransfer(
            fileId = 0,
            remoteUniqueId = key,
            fileName = fileName,
            isDownload = true,
            totalSize = roughTotal,
            localPath = null,
            onDropped = { transferRepository.releaseUpload(key) }
        ) {
            var cancelled = false
            val reason = try {
                if (cancelSignal.isCompleted) throw UploadCancelled()
                downloadSpecialFile(slot, chatId, head, split, encrypted, fileName, createdAt, key, cancelSignal)
            } catch (_: UploadCancelled) {
                cancelled = true
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DriveRepo", "Download of $fileName failed", e)
                e.message ?: "error"
            } finally {
                transferRepository.releaseUpload(key)
            }
            when {
                cancelled -> {
                    transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.CANCELLED)
                }
                reason == null -> {
                    transferRepository.updateTransferManual(key, 1f, TransferRepository.Status.COMPLETED)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        Toast.makeText(context, R.string.save_success, Toast.LENGTH_SHORT).show()
                    }
                }
                else -> {
                    transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.FAILED + ": " + reason)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(R.string.save_file_error) + ": " + reason, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Returns null when the file was saved, otherwise the reason it was not. */
    private suspend fun downloadSpecialFile(
        slot: String, chatId: Long, head: TdApi.Message, split: SplitMetadata?, encrypted: Boolean,
        fileName: String, createdAt: Long, key: String,
        cancelSignal: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    ): String? {
        if (cancelSignal?.isCompleted == true) throw UploadCancelled()
        val parts: List<TdApi.Message> = if (split != null) {
            splitPartsInOrder(slot, chatId, split.groupId, split.totalParts)
                ?: return context.getString(R.string.download_parts_missing)
        } else listOf(head)
        val partFiles = parts.map { tdFileOf(it) ?: return context.getString(R.string.download_unavailable) }
        val sizes = partFiles.map { if (it.expectedSize > 0L) it.expectedSize else it.size }
        val cipherTotal = sizes.sum()
        val biggest = sizes.maxOrNull() ?: 0L
        // Room for: one part in Telegram's cache, its decrypted copy, and the saved file itself.
        val needed = cipherTotal + biggest + (if (encrypted) biggest else 0L) + 64L * 1024 * 1024
        if (!FileUtils.hasEnoughSpace(context, needed)) return context.getString(R.string.download_no_space)
        val expectedPlain = expectedPlainSize(split, encrypted, cipherTotal)
        val expectedSha256 = split?.let { currentManifest.splitFileMasters[it.groupId]?.sha256.orEmpty() }.orEmpty()
        var failure: String? = null
        val saved = transferRepository.saveToPublicDownloadsFrom(fileName, createdAt) { output ->
            try {
                val written = writeJoinedParts(
                    slot = slot,
                    chatId = chatId,
                    parts = parts,
                    sizes = sizes,
                    encrypted = encrypted,
                    dropFromCache = split != null,
                    output = output,
                    transferKey = key,
                    cancelSignal = cancelSignal,
                    expectedSha256 = expectedSha256
                ) { p ->
                    transferRepository.updateTransferManual(key, p.coerceIn(0f, 0.99f), TransferRepository.Status.DOWNLOADING, throttled = true)
                }
                if (expectedPlain != null && written != expectedPlain) {
                    throw java.io.IOException(context.getString(R.string.split_size_mismatch, written, expectedPlain))
                }
            } catch (e: java.io.IOException) {
                failure = e.message
                throw e
            }
        }
        if (cancelSignal?.isCompleted == true) throw UploadCancelled()
        return if (saved) null else (failure ?: context.getString(R.string.save_file_error))
    }

    /** The size the joined (and decrypted) file must have, when it is known. */
    private fun expectedPlainSize(split: SplitMetadata?, encrypted: Boolean, cipherTotal: Long): Long? {
        val master = split?.let { currentManifest.splitFileMasters[it.groupId]?.totalSize?.takeIf { s -> s > 0L } }
        return when {
            master != null -> master
            !encrypted -> cipherTotal
            else -> null
        }
    }

    /**
     * Downloads [parts] one after another and writes them, decrypted when needed, into [output].
     * A part whose download stops moving for [PART_STALL_MS] is started again (TDLib keeps what it
     * already has), at most [PART_DOWNLOAD_TRIES] times. Returns the bytes written.
     * If [expectedSha256] is non-blank (D-01), verifies the joined plaintext SHA-256 and throws
     * an honest [java.io.IOException] on mismatch.
     */
    private suspend fun writeJoinedParts(
        slot: String, chatId: Long, parts: List<TdApi.Message>, sizes: List<Long>, encrypted: Boolean,
        dropFromCache: Boolean, output: java.io.OutputStream,
        transferKey: String? = null,
        cancelSignal: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        expectedSha256: String = "",
        onProgress: (Float) -> Unit
    ): Long {
        val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
        val digest = if (expectedSha256.isNotBlank()) java.security.MessageDigest.getInstance("SHA-256") else null
        val targetOut: java.io.OutputStream = if (digest != null) java.security.DigestOutputStream(output, digest) else output
        val cipherTotal = sizes.sum().coerceAtLeast(1L)
        var written = 0L
        var cipherDone = 0L
        for ((index, part) in parts.withIndex()) {
            if (cancelSignal?.isCompleted == true) throw UploadCancelled()
            if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) throw java.io.IOException("Account changed")
            val fresh = (withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, TdApi.GetMessage(chatId, part.id)) } as? TdApi.Message)
                ?.let { tdFileOf(it) } ?: throw java.io.IOException(context.getString(R.string.download_parts_missing))
            val fileId = fresh.id
            userRequestedFileIds.add(fileId)
            val doneBefore = cipherDone
            val path = downloadPartWithRetry(slot, fileId, transferKey, cancelSignal) { downloaded ->
                onProgress(((doneBefore + downloaded).toFloat() / cipherTotal))
            }
            if (cancelSignal?.isCompleted == true) throw UploadCancelled()
            val partOnDisk = java.io.File(path)
            if (encrypted) {
                val plain = java.io.File.createTempFile("export-", ".tmp", context.cacheDir)
                try {
                    driveKeyRing.decryptFile(partOnDisk, plain)
                    plain.inputStream().use { written += it.copyTo(targetOut) }
                } finally {
                    plain.delete()
                }
            } else {
                partOnDisk.inputStream().use { written += it.copyTo(targetOut) }
            }
            if (dropFromCache) {
                // A part (up to ~2 GB) is not kept in Telegram's cache once it is in the joined file.
                telegramClient.sendToSlot(slot, TdApi.DeleteFile(fileId)) {}
            } else {
                // A single file stays in Telegram's cache like any other download (opening it later is instant).
                fresh.remote.uniqueId.takeIf { it.isNotEmpty() }?.let { slotDao.updateLocalPathByUniqueId(it, path) }
            }
            cipherDone += sizes[index]
            onProgress(cipherDone.toFloat() / cipherTotal)
        }
        if (digest != null) {
            val actualHex = SplitParts.toHex(digest.digest())
            if (!actualHex.equals(expectedSha256.trim(), ignoreCase = true)) {
                throw java.io.IOException("Split file integrity check failed (SHA-256 mismatch)")
            }
        }
        return written
    }

    /** Downloads one Telegram file completely and returns its path; restarts a download that stalls. */
    private suspend fun downloadPartWithRetry(
        slot: String,
        fileId: Int,
        transferKey: String? = null,
        cancelSignal: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        onBytes: (Long) -> Unit
    ): String {
        var lastError: String? = null
        repeat(PART_DOWNLOAD_TRIES) { attempt ->
            if (cancelSignal?.isCompleted == true) throw UploadCancelled()
            var lastMoveAt = System.currentTimeMillis()
            var lastBytes = -1L
            transferKey?.let { transferRepository.registerActiveDownload(it, slot, fileId) }
            val progressJob = scope.launch {
                telegramClient.allSlotFileUpdates.collect { (s, u) ->
                    if (s == slot && u.file.id == fileId) {
                        val b = u.file.local.downloadedSize
                        if (b != lastBytes) {
                            lastBytes = b
                            lastMoveAt = System.currentTimeMillis()
                            onBytes(b)
                        }
                    }
                }
            }
            val result = try {
                kotlinx.coroutines.coroutineScope {
                    val d = async { sendForAccount(slot, TdApi.DownloadFile(fileId, 16, 0, 0, true)) }
                    var stalled = false
                    var cancelled = false
                    while (d.isActive) {
                        if (cancelSignal?.isCompleted == true) {
                            cancelled = true
                            d.cancel()
                            break
                        }
                        kotlinx.coroutines.delay(500L)
                        if (cancelSignal?.isCompleted == true) {
                            cancelled = true
                            d.cancel()
                            break
                        }
                        if (d.isActive && System.currentTimeMillis() - lastMoveAt > PART_STALL_MS) {
                            stalled = true
                            d.cancel()
                        }
                    }
                    if (cancelled) {
                        telegramClient.sendToSlot(slot, TdApi.CancelDownloadFile(fileId, false)) {}
                        throw UploadCancelled()
                    }
                    if (stalled) null else d.await()
                }
            } finally {
                progressJob.cancel()
                transferKey?.let { transferRepository.clearActiveDownload(it) }
            }
            if (cancelSignal?.isCompleted == true) throw UploadCancelled()
            val file = result as? TdApi.File
            val path = file?.takeIf { it.local.isDownloadingCompleted }?.local?.path
            if (!path.isNullOrEmpty() && java.io.File(path).isFile) return path
            lastError = (result as? TdApi.Error)?.message ?: if (result == null) "Download stopped moving" else null
            if (result == null) telegramClient.sendToSlot(slot, TdApi.CancelDownloadFile(fileId, false)) {}
            if (attempt < PART_DOWNLOAD_TRIES - 1) kotlinx.coroutines.delay(3_000L)
        }
        throw java.io.IOException(lastError ?: context.getString(R.string.download_unavailable))
    }

    /**
     * Joins a big file stored in parts (decrypting each part when needed) into the app's cache, so it
     * can be opened in the app or handed to another app. Reuses a joined copy that is already there.
     */
    suspend fun joinSplitToCache(file: DriveItem.File, onProgress: (Float) -> Unit): File {
        val group = file.splitGroupId ?: throw java.io.IOException(context.getString(R.string.download_unavailable))
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val dir = File(context.cacheDir, "joined/" + com.awd.teledrive.core.utils.SafeFileName.of(group)).apply { mkdirs() }
        val target = File(dir, com.awd.teledrive.core.utils.SafeFileName.of(file.name))
        if (target.isFile && target.length() == file.size && file.size > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        val parts = splitPartsInOrder(slot, file.parentChatId, group, file.totalParts)
            ?: throw java.io.IOException(context.getString(R.string.download_parts_missing))
        val sizes = parts.map { m -> tdFileOf(m)?.let { if (it.expectedSize > 0L) it.expectedSize else it.size } ?: 0L }
        val cipherTotal = sizes.sum()
        val needed = cipherTotal + (sizes.maxOrNull() ?: 0L) * (if (file.isEncrypted) 2 else 1) + 64L * 1024 * 1024
        if (!FileUtils.hasEnoughSpace(context, needed, dir)) throw java.io.IOException(context.getString(R.string.download_no_space))
        val meta = SplitMetadata(group, 0, file.totalParts, file.name)
        val expected = expectedPlainSize(meta, file.isEncrypted, cipherTotal)
        val expectedSha256 = currentManifest.splitFileMasters[group]?.sha256.orEmpty()
        val tmp = File(dir, target.name + ".part")
        try {
            val written = java.io.FileOutputStream(tmp).use { out ->
                writeJoinedParts(
                    slot = slot,
                    chatId = file.parentChatId,
                    parts = parts,
                    sizes = sizes,
                    encrypted = file.isEncrypted,
                    dropFromCache = true,
                    output = out,
                    expectedSha256 = expectedSha256,
                    onProgress = onProgress
                )
            }
            if (expected != null && written != expected) {
                throw java.io.IOException(context.getString(R.string.split_size_mismatch, written, expected))
            }
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException(context.getString(R.string.save_file_error))
            return target
        } finally {
            tmp.delete()
        }
    }

    /**
     * The messages of a split file in part order, or null when a part cannot be found (the file is
     * broken). Known ids (database rows, master record) are tried first, then Telegram's search.
     */
    private suspend fun splitPartsInOrder(slot: String, chatId: Long, group: String, totalParts: Int): List<TdApi.Message>? {
        if (totalParts <= 0) return null
        val found = collectSplitParts(slot, chatId, group, totalParts)
        return if ((0 until totalParts).all { it in found }) (0 until totalParts).map { found.getValue(it) } else null
    }

    /** The parts of a split file that exist in Telegram right now, by part index (may be incomplete). */
    private suspend fun collectSplitParts(slot: String, chatId: Long, group: String, totalParts: Int): Map<Int, TdApi.Message> {
        val found = HashMap<Int, TdApi.Message>()
        fun take(m: TdApi.Message) {
            if (m.sendingState != null) return // still sending or failed: not a part yet
            val meta = messageCaptionText(m)?.let { parseSplitMetadata(it) } ?: return
            if (m.chatId == chatId && meta.groupId == group && meta.totalParts == totalParts && meta.partIndex in 0 until totalParts) {
                found.putIfAbsent(meta.partIndex, m)
            }
        }
        val known = LinkedHashSet<Long>()
        val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
        runCatching { slotDao.getSplitPartsByGroupsInChatSync(chatId, listOf(group)) }.getOrDefault(emptyList())
            .forEach { known += it.id }
        currentManifest.splitFileMasters[group]?.partMessageIds?.let { known += it }
        for (id in known) {
            if (found.size == totalParts) break
            (withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, TdApi.GetMessage(chatId, id)) } as? TdApi.Message)?.let { take(it) }
        }
        var from = 0L
        var page = 0
        while (found.size < totalParts && page < 20) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = group
            req.fromMessageId = from
            req.limit = 100
            val (msgs, next) = searchResultMessages(withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, req) }) ?: break
            msgs.forEach { take(it) }
            if (msgs.isEmpty() || next == 0L || next == from) break
            from = next
            page++
        }
        return found
    }

    private fun setSplitStatus(groupId: String, status: SplitUploadStatus?) {
        _splitStatus.value = if (status == null) _splitStatus.value - groupId else _splitStatus.value + (groupId to status)
        // The drive index follows this bump, so "Uploading 1/2" appears and disappears by itself.
        _manifestVersion.value = _manifestVersion.value + 1
        // Starred / Offline / Trash / all-files lists refresh on this one.
        _folderColorVersion.value = System.currentTimeMillis()
    }

    /**
     * Every copy of every part of split upload [group] that Telegram has right now: sent, still
     * sending (also sends TDLib continues by itself after an app restart) or failed. Null when
     * Telegram did not answer, so nothing may be decided (a part could be sent twice).
     */
    private suspend fun findPartCopies(slot: String, chatId: Long, group: String, totalParts: Int): Map<Int, List<PartCopy>>? {
        val byId = LinkedHashMap<Long, Pair<Int, PartCopy>>()
        fun take(m: TdApi.Message) {
            val meta = messageCaptionText(m)?.let { parseSplitMetadata(it) } ?: return
            if (m.chatId != chatId || meta.groupId != group || meta.totalParts != totalParts || meta.partIndex !in 0 until totalParts) return
            val copy = when (m.sendingState) {
                null -> PartCopy.Sent(m.id)
                is TdApi.MessageSendingStateFailed -> PartCopy.Failed(m.id)
                else -> PartCopy.Pending(m.id)
            }
            byId[m.id] = meta.partIndex to copy
        }
        // Messages this phone is still sending live only in the local history.
        var from = 0L
        for (page in 0 until 3) {
            val res = withTimeoutOrNull(30_000L) { sendForAccount(slot, TdApi.GetChatHistory(chatId, from, 0, 100, true)) } as? TdApi.Messages ?: break
            val msgs = res.messages.orEmpty().filterNotNull()
            msgs.forEach { take(it) }
            if (msgs.isEmpty()) break
            from = msgs.last().id
        }
        val known = LinkedHashSet<Long>()
        val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
        runCatching { slotDao.getSplitPartsByGroupsInChatSync(chatId, listOf(group)) }.getOrDefault(emptyList())
            .forEach { known += it.id }
        currentManifest.splitFileMasters[group]?.partMessageIds?.let { known += it }
        splitJobStore.load(group)?.doneIds?.let { known += it }
        for (id in known) {
            if (id in byId) continue
            (withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, TdApi.GetMessage(chatId, id)) } as? TdApi.Message)?.let { take(it) }
        }
        var answered = false
        from = 0L
        var page = 0
        while (page < 20) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = group
            req.fromMessageId = from
            req.limit = 100
            val (msgs, next) = searchResultMessages(withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, req) }) ?: break
            answered = true
            msgs.forEach { take(it) }
            if (msgs.isEmpty() || next == 0L || next == from) break
            from = next
            page++
        }
        if (!answered) return null
        return byId.values.groupBy({ it.first }, { it.second })
    }

    private fun copyWithProgressAndSha256(from: File, to: File, onProgress: (Float) -> Unit): String {
        val total = from.length().coerceAtLeast(1L)
        val tmp = File(to.parentFile, to.name + ".tmp")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        java.io.FileInputStream(from).use { input ->
            java.io.FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(1024 * 1024)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    md.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    done += read
                    onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
                out.fd.sync()
            }
        }
        to.delete()
        if (!tmp.renameTo(to)) throw java.io.IOException("Could not store the file for the upload")
        return SplitParts.toHex(md.digest())
    }

    private val splitRetryDelayMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** A paused big upload tries again by itself: 1 min, then doubling up to 10 min (while the app runs). */
    private fun scheduleSplitRetry(groupId: String) {
        val delayMs = ((splitRetryDelayMs[groupId] ?: 30_000L) * 2).coerceAtMost(10 * 60_000L)
        splitRetryDelayMs[groupId] = delayMs
        scope.launch {
            kotlinx.coroutines.delay(delayMs)
            resumeSplitUploads()
        }
    }

    /** Part [index] on disk, cut from the job's source file when needed. Null when it cannot exist any more. */
    private fun ensureSplitPart(job: SplitUploadJob, index: Int): File? {
        splitJobStore.existingPart(job, index)?.let { return it }
        val source = job.sourcePath?.let { File(it) } ?: return null
        if (!source.isFile || source.length() != job.totalSize || job.partSize <= 0L) return null
        val length = SplitParts.partLength(job.totalSize, job.partSize, index)
        val dir = splitJobStore.jobDir(job.groupId)
        if (!FileUtils.hasEnoughSpace(context, length + 16L * 1024 * 1024, dir)) {
            throw java.io.IOException("Not enough free space for part ${index + 1}")
        }
        return SplitParts.cut(source, index, job.partSize, File(dir, job.partFileName(index)))
    }

    private fun splitPausedKey(groupId: String) = "split_paused_$groupId"

    /**
     * Uploads the parts of one big file, one after another, and writes the journal after every part.
     * Called with [splitUploadMutex] held. Before every part, Telegram is asked what it already has
     * ([findPartCopies] + [SplitResumePlan]): a part that is still being sent is waited for, a failed copy
     * is deleted and sent again, so no part is sent twice. The transfer service is held for the whole job
     * (it must not stop between two parts). Any error pauses the job (journal and file stay); only a user
     * cancel, or a source file that is gone, ends it and removes what was sent.
     *
     * Returns true when the job paused and should be tried again later.
     */
    private suspend fun runSplitJob(start: SplitUploadJob, resumed: Boolean, incomingId: String? = null): Boolean {
        val effectiveIncomingId = incomingId ?: seedIncomingPlaceholderForSplitJob(start)
        val laneKey = "split_lane_${start.groupId}"
        val laneCancelSignal = transferRepository.cancelSignal(laneKey)
        return try {
            transferRepository.withUploadLane(laneKey, isBig = true, cancelSignal = laneCancelSignal) {
                splitUploadMutex.withLock {
                    runSplitJobInBigLane(start, resumed, effectiveIncomingId, laneKey, laneCancelSignal)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (laneCancelSignal.isCompleted || effectiveIncomingId in cancelledIncomingIds) {
                homeIncomingUploadStore.markCancelled(effectiveIncomingId)
                // Clean up journal if cancelled while waiting for the big lane.
                val ids = LinkedHashSet<Long>(start.doneIds)
                findPartCopies(start.slot, start.chatId, start.groupId, start.partCount)?.values?.flatten()?.forEach { ids += it.messageId }
                val gone = deleteMessagesConfirmed(start.slot, start.chatId, ids.toList())
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == start.slot) {
                    gone.forEach { driveDao.deleteItemCompletely(it, start.chatId) }
                }
                splitJobStore.delete(start.groupId)
                splitRetryDelayMs.remove(start.groupId)
                setSplitStatus(start.groupId, null)
                false
            } else {
                throw e
            }
        } finally {
            transferRepository.releaseUpload(laneKey)
        }
    }

    private suspend fun runSplitJobInBigLane(
        start: SplitUploadJob,
        resumed: Boolean,
        effectiveIncomingId: String,
        laneKey: String,
        laneCancelSignal: kotlinx.coroutines.CompletableDeferred<Unit>
    ): Boolean {
        var job = start
        val runStartedAt = System.currentTimeMillis()
        val holdKey = "split_${job.groupId}"
        fun isSplitCancelled(): Boolean =
            laneCancelSignal.isCompleted ||
                transferRepository.wasCancelledByUser(laneKey, runStartedAt) ||
                transferRepository.cancelAllPressedSince(runStartedAt) ||
                effectiveIncomingId in cancelledIncomingIds
        val tags = (if (job.virtualFolderId != null && job.virtualFolderId != "0") "[VF:${job.virtualFolderId}]" else "") +
            (if (job.originalTimestampMillis > 0L) "[OTIME:${job.originalTimestampMillis}]" else "")
        fun publish(running: Boolean) {
            setSplitStatus(job.groupId, SplitUploadStatus(job.doneIds.size, job.partCount, job.totalSize, running))
            if (running) {
                val n = (job.doneIds.size + 1).coerceAtMost(job.partCount)
                transferRepository.holdService(holdKey, job.fileName + " · " + context.getString(R.string.split_uploading_n, n, job.partCount))
                homeIncomingUploadStore.updateSplitParts(
                    id = effectiveIncomingId,
                    doneParts = job.doneIds.size,
                    totalParts = job.partCount,
                    progress = IncomingUploadMatcher.splitProgress(job.doneIds.size, job.partCount, 0f),
                    statusDetail = context.getString(R.string.incoming_part_progress, n, job.partCount)
                )
            }
        }
        transferRepository.removeTransfer(splitPausedKey(job.groupId))
        publish(running = true)
        startTransferService()
        var failures = 0
        var cancelled = false
        var fatal = false
        var paused = false
        var waitForAccount = false
        try {
            while (true) {
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != job.slot) {
                    waitForAccount = true // continues when this account is active again
                    break
                }
                if (isSplitCancelled()) {
                    cancelled = true
                    break
                }
                var failed = false
                val copies = findPartCopies(job.slot, job.chatId, job.groupId, job.partCount)
                if (isSplitCancelled()) {
                    cancelled = true
                    break
                }
                if (copies == null) {
                    failed = true // Telegram did not answer: deciding now could send a part twice
                } else {
                    val plan = SplitResumePlan.next(job.partCount, job.doneIds, copies)
                    if (plan.deleteIds.isNotEmpty()) {
                        val gone = deleteMessagesConfirmed(job.slot, job.chatId, plan.deleteIds)
                        gone.forEach { driveDao.deleteItemCompletely(it, job.chatId) }
                    }
                    if (plan.doneIds != job.doneIds) {
                        job = job.copy(doneIds = plan.doneIds)
                        splitJobStore.save(job)
                        publish(running = true)
                    }
                    when (val action = plan.action) {
                        is SplitResumePlan.Action.Complete -> break
                        is SplitResumePlan.Action.Wait -> {
                            // TDLib is still sending this part (for example it continued after an app restart).
                            val deferred = pendingMessageSends.getOrPut(SendKey(job.slot, job.chatId, action.messageId)) { kotlinx.coroutines.CompletableDeferred() }
                            completedMessageSends.remove(SendKey(job.slot, job.chatId, action.messageId))?.let { deferred.complete(it) }
                            if (failedMessageSends.remove(SendKey(job.slot, job.chatId, action.messageId)) == true) deferred.complete(null)
                            var userCancelled = false
                            // The part's file, so a send that stopped moving is noticed (3.15.0).
                            val partFileId = (kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                                sendForAccount(job.slot, TdApi.GetMessage(job.chatId, action.messageId))
                            } as? TdApi.Message)?.let { m -> (m.content as? TdApi.MessageDocument)?.document?.document?.id } ?: 0
                            var stalled = false
                            val sent = kotlinx.coroutines.coroutineScope {
                                val w = async {
                                    when (val o = awaitSendOutcome(job.chatId, action.messageId, deferred, partFileId, laneCancelSignal, slot = job.slot)) {
                                        is SendOutcome.Sent -> o.message
                                        is SendOutcome.Stalled -> { stalled = true; null }
                                        is SendOutcome.Cancelled -> { userCancelled = true; null }
                                        else -> null
                                    }
                                }
                                while (w.isActive) {
                                    if (isSplitCancelled()) {
                                        userCancelled = true
                                        w.cancel()
                                        break
                                    }
                                    kotlinx.coroutines.delay(500L)
                                }
                                if (userCancelled) null else w.await()
                            }
                            if (userCancelled || isSplitCancelled()) {
                                cancelled = true
                                break
                            }
                            if (stalled) {
                                // Delete the stuck copy: the next round sends this part again.
                                val gone = deleteMessagesConfirmed(job.slot, job.chatId, listOf(action.messageId))
                                gone.forEach { driveDao.deleteItemCompletely(it, job.chatId) }
                            }
                            if (sent != null && sent.id != 0L && job.doneIds.size == action.index) {
                                job = job.withDone(sent.id)
                                splitJobStore.save(job)
                                splitJobStore.existingPart(job, action.index)?.delete()
                                failures = 0
                                publish(running = true)
                            } else {
                                failed = true
                            }
                        }
                        is SplitResumePlan.Action.Send -> {
                            if (isSplitCancelled()) {
                                cancelled = true
                                break
                            }
                            val index = action.index
                            val part = ensureSplitPart(job, index)
                            if (isSplitCancelled()) {
                                cancelled = true
                                break
                            }
                            if (part == null) {
                                Log.w("DriveRepo", "Split upload ${job.groupId}: part $index cannot be made (file gone or changed)")
                                fatal = true
                                break
                            }
                            val startedAt = System.currentTimeMillis()
                            val finished = kotlinx.coroutines.CompletableDeferred<Long?>()
                            var transferKey: String? = null
                            val partLabel = context.getString(R.string.incoming_part_progress, index + 1, job.partCount)
                            uploadSinglePart(
                                part.absolutePath,
                                job.fileName,
                                job.chatId,
                                job.caption(index, tags),
                                job.virtualFolderId,
                                deleteSourceAfter = true,
                                encryptFile = job.encrypt,
                                sendAsDirectMedia = false,
                                originalTimestampMillis = job.originalTimestampMillis,
                                onUploadFinished = { messageId -> finished.complete(messageId) },
                                keepSourceOnFailure = true,
                                onQueued = { key ->
                                    transferKey = key
                                    homeIncomingUploadStore.bindTransferKey(effectiveIncomingId, key)
                                },
                                workDir = splitJobStore.jobDir(job.groupId),
                                incomingId = effectiveIncomingId,
                                bypassUploadLane = true,
                                onPartProgress = { partProg ->
                                    homeIncomingUploadStore.updateSplitParts(
                                        id = effectiveIncomingId,
                                        doneParts = job.doneIds.size,
                                        totalParts = job.partCount,
                                        progress = IncomingUploadMatcher.splitProgress(job.doneIds.size, job.partCount, partProg),
                                        statusDetail = partLabel
                                    )
                                }
                            )
                            val messageId = finished.await()
                            if (messageId != null && messageId != 0L) {
                                job = job.withDone(messageId)
                                splitJobStore.save(job)
                                failures = 0
                                publish(running = true)
                            } else {
                                val key = transferKey
                                if ((key != null && transferRepository.wasCancelledByUser(key, startedAt)) ||
                                    isSplitCancelled()
                                ) {
                                    cancelled = true
                                    break
                                }
                                failed = true
                            }
                        }
                    }
                }
                if (failed) {
                    if (isSplitCancelled()) {
                        cancelled = true
                        break
                    }
                    failures++
                    if (failures > SPLIT_PART_RETRIES) {
                        paused = true
                        break
                    }
                    publish(running = false)
                    kotlinx.coroutines.withTimeoutOrNull(SPLIT_RETRY_DELAY_MS) { laneCancelSignal.await() }
                    if (isSplitCancelled()) {
                        cancelled = true
                        break
                    }
                    startTransferService()
                    publish(running = true)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            transferRepository.releaseService(holdKey)
            throw e
        } catch (e: Exception) {
            Log.e("DriveRepo", "Split upload ${job.groupId} paused after an error", e)
            paused = true
        }
        transferRepository.releaseService(holdKey)
        when {
            cancelled || fatal -> {
                // Remove every copy of every part, so no half file stays in Telegram.
                val ids = LinkedHashSet<Long>(job.doneIds)
                findPartCopies(job.slot, job.chatId, job.groupId, job.partCount)?.values?.flatten()?.forEach { ids += it.messageId }
                val gone = deleteMessagesConfirmed(job.slot, job.chatId, ids.toList())
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == job.slot) {
                    gone.forEach { driveDao.deleteItemCompletely(it, job.chatId) }
                }
                if (gone.size < ids.size) {
                    Log.w("DriveRepo", "Split upload ${job.groupId} ended; ${ids.size - gone.size} part message(s) could not be deleted")
                }
                splitJobStore.delete(job.groupId)
                splitRetryDelayMs.remove(job.groupId)
                setSplitStatus(job.groupId, null)
                if (fatal) {
                    val reason = context.getString(R.string.split_source_lost)
                    homeIncomingUploadStore.markFailed(effectiveIncomingId, reason)
                    transferRepository.addTransfer(
                        0, "split_failed_" + job.groupId, job.fileName, false, job.totalSize,
                        status = TransferRepository.Status.FAILED + ": " + reason
                    )
                } else {
                    homeIncomingUploadStore.markCancelled(effectiveIncomingId)
                }
                return false
            }
            !paused && !waitForAccount && job.isComplete -> {
                // Only a complete file gets its master record.
                sendSplitMasterMetadata(
                    job.groupId, job.fileName, job.totalSize, FileUtils.getMimeType(job.fileName),
                    job.partCount, job.virtualFolderId, job.encrypt, job.doneIds, job.originalTimestampMillis, job.chatId, job.sha256
                )
                splitJobStore.delete(job.groupId)
                splitRetryDelayMs.remove(job.groupId)
                setSplitStatus(job.groupId, null)
                homeIncomingUploadStore.markCompleted(
                    effectiveIncomingId,
                    finalMessageId = job.doneIds.firstOrNull(),
                    splitGroupId = job.groupId
                )
                return false
            }
            waitForAccount -> {
                publish(running = false)
                return false
            }
            else -> {
                // Paused: the journal and the file stay, the upload continues later by itself.
                publish(running = false)
                val pausedMsg = context.getString(R.string.split_upload_paused)
                homeIncomingUploadStore.markFailed(effectiveIncomingId, pausedMsg)
                transferRepository.addTransfer(
                    0, splitPausedKey(job.groupId), job.fileName, false,
                    job.totalSize, status = TransferRepository.Status.FAILED + ": " + pausedMsg
                )
                return true
            }
        }
    }

    /**
     * Continues big uploads that stopped (app closed, no network, error). Safe to call any time:
     * on Telegram ready, on app start/foreground, after an account switch and by the retry timer.
     */
    /**
     * Journal for a small upload: a staged copy is moved into the job folder (never swept as cache),
     * so the upload can continue after Android closed the app. Null = upload without a journal.
     */
    private fun createUploadJob(
        slot: String,
        sourceFile: File,
        fileName: String,
        chatId: Long,
        virtualFolderId: String?,
        encrypt: Boolean,
        sendAsDirectMedia: Boolean,
        originalTimestampMillis: Long,
        caption: String,
        selectionOrder: Long = 0L
    ): UploadJob? = try {
        val key = "j" + System.nanoTime()
        val dir = uploadJobStore.jobDir(key)
        val source = if (CacheFiles.isStagedUploadCopy(context, sourceFile)) {
            val target = File(File(dir, "f").apply { mkdirs() }, SafeFileName.of(fileName))
            if (sourceFile.renameTo(target)) {
                sourceFile.parentFile?.let { d -> if (d.listFiles().isNullOrEmpty()) d.delete() }
                target
            } else {
                dir.deleteRecursively()
                null
            }
        } else {
            sourceFile
        }
        source?.let {
            UploadJob(
                key = key,
                slot = slot,
                fileName = fileName,
                chatId = chatId,
                virtualFolderId = virtualFolderId,
                encrypt = encrypt,
                sendAsDirectMedia = sendAsDirectMedia,
                originalTimestampMillis = originalTimestampMillis,
                size = it.length(),
                sourcePath = it.absolutePath,
                caption = caption,
                createdAt = System.currentTimeMillis(),
                selectionOrder = selectionOrder
            ).also { job -> uploadJobStore.save(job) }
        }
    } catch (e: Exception) {
        Log.w("DriveRepo", "Upload journal not created", e)
        null
    }

    private fun startJobUpload(
        job: UploadJob,
        onFinished: ((Long?) -> Unit)? = null,
        incomingId: String? = null,
        stagedFromUri: Boolean = false,
        submittedAtMs: Long = 0L
    ) {
        if (job.key in permanentlyCancelledJobKeys) {
            scope.launch(Dispatchers.IO) { runCatching { uploadJobStore.delete(job.key) } }
            runningUploadJobs.remove(job.key)
            incomingId?.let { homeIncomingUploadStore.markCancelled(it) }
            runCatching { onFinished?.invoke(null) }
            return
        }
        runningUploadJobs.add(job.key)
        val hasDiskSource = job.sourcePath.isNotBlank() && File(job.sourcePath).isFile
        val parsedUri = job.sourceUri?.takeIf { it.isNotBlank() }?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        if (!hasDiskSource && parsedUri == null) {
            uploadJobStore.delete(job.key)
            runningUploadJobs.remove(job.key)
            val reason = context.getString(R.string.upload_source_gone)
            incomingId?.let { homeIncomingUploadStore.markFailed(it, reason) }
            runCatching { onFinished?.invoke(null) }
            transferRepository.addTransfer(
                0, "upload_gone_" + job.key, job.fileName, false, job.size,
                status = TransferRepository.Status.FAILED + ": " + reason
            )
            return
        }
        uploadSinglePart(
            filePath = if (hasDiskSource) job.sourcePath else "",
            originalFileName = job.fileName,
            targetChatId = job.chatId,
            caption = job.caption,
            virtualFolderId = job.virtualFolderId,
            encryptFile = job.encrypt,
            sendAsDirectMedia = job.sendAsDirectMedia,
            originalTimestampMillis = job.originalTimestampMillis,
            onUploadFinished = onFinished,
            jobKey = job.key,
            incomingId = incomingId,
            stagedFromUri = stagedFromUri || parsedUri != null,
            submittedAtMs = submittedAtMs,
            selectionOrder = job.selectionOrder,
            sourceUri = if (hasDiskSource) null else parsedUri,
            expectedSizeBytes = job.size
        )
    }

    /** Uploads on their way, by chat|folder|name|size (a second pick of the same file is skipped). */
    private val inFlightUploads: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val skippedDuplicates = java.util.concurrent.atomic.AtomicInteger(0)

    private fun reportDuplicateSkipped() {
        if (skippedDuplicates.getAndIncrement() != 0) return
        scope.launch {
            kotlinx.coroutines.delay(1_500L)
            val n = skippedDuplicates.getAndSet(0)
            if (n > 0) kotlinx.coroutines.withContext(Dispatchers.Main) {
                Toast.makeText(context, context.getString(R.string.upload_duplicate_skipped, n), Toast.LENGTH_LONG).show()
            }
        }
    }

    private val uploadResumeMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Small uploads that were cut off (the app was closed) continue: what Telegram already has is
     * checked first, so no file is sent twice (a send TDLib continued by itself is waited for).
     */
    fun resumeUploadJobs() {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        scope.launch {
            uploadResumeMutex.withLock {
                val ready = withTimeoutOrNull(15_000L) { sendTdSuspend(TdApi.GetAuthorizationState()) } is TdApi.AuthorizationStateReady
                if (!ready) return@withLock
                // A job folder without a journal is what a crash while creating it leaves behind.
                runCatching { uploadJobStore.orphanDirs().filter { it.lastModified() < processStartedAt }.forEach { it.deleteRecursively() } }
                val jobs = runCatching { uploadJobStore.loadAll() }.getOrDefault(emptyList())
                    .filter { it.slot == slot && it.key !in runningUploadJobs }
                for (job in jobs) {
                    if (job.key in permanentlyCancelledJobKeys) {
                        runCatching { uploadJobStore.delete(job.key) }
                        continue
                    }
                    try {
                        resumeUploadJob(job)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("DriveRepo", "Resuming upload ${job.key} failed", e)
                        runningUploadJobs.remove(job.key)
                    }
                }
            }
        }
    }

    private suspend fun resumeUploadJob(job: UploadJob) {
        if (job.key in permanentlyCancelledJobKeys) {
            runCatching { uploadJobStore.delete(job.key) }
            return
        }
        runningUploadJobs.add(job.key)
        val incomingId = seedIncomingPlaceholderForUploadJob(job)
        val copies = findUploadCopies(job)
        if (job.key in permanentlyCancelledJobKeys || incomingId in cancelledIncomingIds) {
            runCatching { uploadJobStore.delete(job.key) }
            runningUploadJobs.remove(job.key)
            homeIncomingUploadStore.remove(incomingId)
            return
        }
        if (copies == null) {
            runningUploadJobs.remove(job.key) // Telegram did not answer: try again on the next trigger
            return
        }
        val plan = UploadResumePlan.plan(copies)
        if (plan.deleteIds.isNotEmpty()) {
            deleteMessagesConfirmed(job.slot, job.chatId, plan.deleteIds).forEach { driveDao.deleteItemCompletely(it, job.chatId) }
        }
        when (val action = plan.action) {
            is UploadResumePlan.Action.Done -> {
                Log.i("DriveRepo", "Upload ${job.key} had arrived before the app closed")
                uploadJobStore.delete(job.key)
                runningUploadJobs.remove(job.key)
                homeIncomingUploadStore.remove(incomingId)
                fetchFiles(if (job.chatId == savedMessagesChatId) null else job.chatId, forceRefresh = true)
            }
            is UploadResumePlan.Action.Send -> startJobUpload(job, incomingId = incomingId)
            is UploadResumePlan.Action.Wait -> scope.launch {
                // TDLib continues this send by itself after the restart: wait for it, never send twice.
                val rowKey = "resume_" + job.key
                homeIncomingUploadStore.bindTransferKey(incomingId, rowKey)
                homeIncomingUploadStore.updateProgress(
                    incomingId,
                    HomeIncomingPhase.UPLOADING,
                    0.5f,
                    statusDetail = context.getString(R.string.incoming_phase_resuming)
                )
                transferRepository.addTransfer(0, rowKey, job.fileName, false, job.size, status = context.getString(R.string.upload_resuming))
                startTransferService()
                transferRepository.holdService(rowKey, job.fileName + " · " + context.getString(R.string.upload_resuming))
                try {
                    val deferred = pendingMessageSends.getOrPut(SendKey(job.slot, job.chatId, action.messageId)) { kotlinx.coroutines.CompletableDeferred() }
                    completedMessageSends.remove(SendKey(job.slot, job.chatId, action.messageId))?.let { deferred.complete(it) }
                    if (failedMessageSends.remove(SendKey(job.slot, job.chatId, action.messageId)) == true) deferred.complete(null)
                    val fileId = (withTimeoutOrNull(20_000L) { sendForAccount(job.slot, TdApi.GetMessage(job.chatId, action.messageId)) } as? TdApi.Message)
                        ?.let { m -> (m.content as? TdApi.MessageDocument)?.document?.document?.id ?: (m.content as? TdApi.MessageVideo)?.video?.video?.id } ?: 0
                    transferRepository.registerActiveSend(rowKey, TransferRepository.ActiveSend(job.chatId, action.messageId, fileId, job.slot))
                    val signal = transferRepository.freshCancelSignal(rowKey)
                    if (job.key in permanentlyCancelledJobKeys || incomingId in cancelledIncomingIds) {
                        signal.complete(Unit)
                    }
                    val resumeReconcileCtx = HomeReconcileContext(
                        diagKey = incomingId,
                        targetProvider = {
                            val uid = if (fileId != 0) liveFileUploadUniqueIds[job.slot to fileId] ?: job.remoteUniqueId else job.remoteUniqueId
                            HomeUploadReconcile.Target(
                                chatId = job.chatId,
                                slot = job.slot,
                                virtualFolderId = IncomingUploadMatcher.normalizeVirtualFolder(job.virtualFolderId),
                                fileName = job.fileName,
                                expectedCaption = job.sentCaption,
                                expectedByteSize = if (job.sentByteSize > 0L) job.sentByteSize else job.size,
                                isEncrypted = job.encrypt,
                                remoteUniqueId = uid,
                                attemptStartedAtMs = if (job.sentAt > 0L) job.sentAt else job.createdAt,
                                preSendMaxConfirmedMsgId = job.preSendMaxConfirmedMsgId
                            )
                        },
                        onConfirming = {
                            val confirmingText = context.getString(R.string.incoming_phase_confirming)
                            transferRepository.updateTransferManual(rowKey, 0.99f, confirmingText)
                            homeIncomingUploadStore.markConfirming(incomingId, statusDetail = confirmingText)
                        }
                    )
                    when (val outcome = awaitSendOutcome(job.chatId, action.messageId, deferred, fileId, signal, slot = job.slot, reconcileContext = resumeReconcileCtx)) {
                        is SendOutcome.Sent -> {
                            transferRepository.updateTransferManual(rowKey, 1f, TransferRepository.Status.COMPLETED)
                            homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = outcome.message.id)
                            uploadJobStore.delete(job.key)
                            runningUploadJobs.remove(job.key)
                        }
                        is SendOutcome.Uncertain -> {
                            // T-UPLOAD-03: Never delete or blindly duplicate a resumed send whose confirmation is uncertain.
                            transferRepository.removeTransfer(rowKey)
                            homeIncomingUploadStore.markUnconfirmed(
                                id = incomingId,
                                statusDetail = context.getString(R.string.incoming_phase_unconfirmed_hint),
                                verifiedAbsent = false
                            )
                            runningUploadJobs.remove(job.key)
                        }
                        is SendOutcome.Cancelled -> {
                            permanentlyCancelledJobKeys.add(job.key)
                            deleteMessagesConfirmed(job.slot, job.chatId, listOf(action.messageId)).forEach { driveDao.deleteItemCompletely(it, job.chatId) }
                            transferRepository.updateTransferManual(rowKey, 0f, TransferRepository.Status.CANCELLED)
                            homeIncomingUploadStore.markCancelled(incomingId)
                            uploadJobStore.delete(job.key)
                            runningUploadJobs.remove(job.key)
                        }
                        else -> {
                            // Re-check chat history before deleting/resending so a late confirmation is never duplicated.
                            val recheck = findUploadCopies(job)
                            val alreadySent = recheck?.filterIsInstance<SentCopy.Sent>()?.firstOrNull()
                            if (alreadySent != null) {
                                UploadLifecycleLogger.retryBlockedDuplicate(incomingId, "resume_recheck")
                                transferRepository.updateTransferManual(rowKey, 1f, TransferRepository.Status.COMPLETED)
                                homeIncomingUploadStore.markCompleted(incomingId, finalMessageId = alreadySent.messageId)
                                uploadJobStore.delete(job.key)
                                runningUploadJobs.remove(job.key)
                            } else {
                                deleteMessagesConfirmed(job.slot, job.chatId, listOf(action.messageId)).forEach { driveDao.deleteItemCompletely(it, job.chatId) }
                                transferRepository.removeTransfer(rowKey)
                                if (job.key !in permanentlyCancelledJobKeys && incomingId !in cancelledIncomingIds) {
                                    startJobUpload(job, incomingId = incomingId)
                                } else {
                                    uploadJobStore.delete(job.key)
                                    runningUploadJobs.remove(job.key)
                                }
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("DriveRepo", "Waiting for upload ${job.key} failed", e)
                    runningUploadJobs.remove(job.key)
                } finally {
                    transferRepository.clearActiveSend(rowKey)
                    transferRepository.releaseService(rowKey)
                    transferRepository.releaseUpload(rowKey)
                }
            }
        }
    }

    /**
     * The messages of an interrupted upload that Telegram has (sent, still sending, failed), found
     * by their caption, remoteUniqueId, and time in the chat. Null when Telegram did not answer.
     */
    private suspend fun findUploadCopies(job: UploadJob): List<SentCopy>? {
        if (job.sentCaption == null) return emptyList() // never sent
        val since = UploadResumePlan.searchCutoffSec(job)
        val out = ArrayList<SentCopy>()
        var from = 0L
        var totalScanned = 0
        for (page in 0 until HomeUploadReconcile.HISTORY_MAX_PAGES) {
            val res = withTimeoutOrNull(30_000L) { sendForAccount(job.slot, TdApi.GetChatHistory(job.chatId, from, 0, 100, false)) }
                as? TdApi.Messages ?: return if (page == 0) null else out
            val msgs = res.messages.orEmpty().filterNotNull()
            if (msgs.isEmpty()) break
            for (m in msgs) {
                totalScanned++
                val tdFile = tdFileOf(m)
                val size = tdFile?.let { HomeUploadReconcile.effectiveTelegramFileSize(it.size, it.expectedSize) }
                val uid = tdFile?.remote?.uniqueId?.takeIf { it.isNotBlank() }
                if (!UploadResumePlan.matchesCopy(job, m.id, m.date.toLong(), messageCaptionText(m).orEmpty(), size, uid)) continue
                out += when (m.sendingState) {
                    null -> SentCopy.Sent(m.id)
                    is TdApi.MessageSendingStateFailed -> SentCopy.Failed(m.id)
                    else -> SentCopy.Pending(m.id)
                }
            }
            val oldest = msgs.last()
            if (job.preSendMaxConfirmedMsgId > 0L && oldest.id <= job.preSendMaxConfirmedMsgId) break
            if (oldest.date < since) break
            if (totalScanned >= HomeUploadReconcile.HISTORY_TARGET_SCAN_COUNT && page >= 4) break
            if (oldest.id == from) break
            from = oldest.id
        }
        return out
    }

    fun resumeSplitUploads() {
        resumeUploadJobs()
        resumeMoveCopyJobs()
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        scope.launch {
            val ready = withTimeoutOrNull(15_000L) { sendTdSuspend(TdApi.GetAuthorizationState()) } is TdApi.AuthorizationStateReady
            if (!ready) return@launch // AuthorizationStateReady calls this again
            val jobs = runCatching { splitJobStore.loadAll() }.getOrDefault(emptyList())
                .filter { it.slot == slot && activeSplitGroups.add(it.groupId) }
            if (jobs.isEmpty()) return@launch
            jobs.forEach {
                setSplitStatus(it.groupId, SplitUploadStatus(it.doneIds.size, it.partCount, it.totalSize, false))
                seedIncomingPlaceholderForSplitJob(it)
            }
            for (job in jobs) {
                try {
                    // Read the journal again: it may have moved on while waiting for the big lane.
                    val current = splitJobStore.load(job.groupId)
                    if (current != null) {
                        val incomingId = seedIncomingPlaceholderForSplitJob(current)
                        if (runSplitJob(current, resumed = true, incomingId = incomingId)) scheduleSplitRetry(job.groupId)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("DriveRepo", "Resuming split upload ${job.groupId} failed", e)
                    scheduleSplitRetry(job.groupId)
                } finally {
                    activeSplitGroups.remove(job.groupId)
                }
            }
        }
    }

    /**
     * Opens a big, not encrypted file stored in parts as one stream the built-in player can read
     * (`tdsplit://...`). Null when a part cannot be found. Close it with [closeSplitStream].
     */
    suspend fun openSplitStream(file: DriveItem.File): String? {
        val group = file.splitGroupId ?: return null
        if (file.isEncrypted || file.totalParts <= 1) return null
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        val messages = splitPartsInOrder(slot, file.parentChatId, group, file.totalParts) ?: return null
        val ids = IntArray(messages.size)
        val sizes = LongArray(messages.size)
        for ((i, m) in messages.withIndex()) {
            val doc = when (val c = m.content) {
                is TdApi.MessageDocument -> c.document.document
                is TdApi.MessageVideo -> c.video.video
                else -> return null
            }
            ids[i] = doc.id
            sizes[i] = if (doc.size > 0L) doc.size else doc.expectedSize
            if (sizes[i] <= 0L) return null
        }
        val stream = com.awd.teledrive.data.stream.SplitStream(
            sizes, com.awd.teledrive.data.stream.TdSplitPartReader(telegramClient, slot, ids, sizes)
        )
        return com.awd.teledrive.data.stream.SplitStreamRegistry.uriFor(
            com.awd.teledrive.data.stream.SplitStreamRegistry.register(stream)
        )
    }

    fun closeSplitStream(uri: String) {
        val token = android.net.Uri.parse(uri).host ?: return
        com.awd.teledrive.data.stream.SplitStreamRegistry.release(token)
    }

    fun downloadForPreview(
        messageId: Long,
        chatId: Long,
        fileName: String,
        onError: ((String) -> Unit)? = null
    ) {
        val resolvedChatId = if (chatId == 0L) savedMessagesChatId else chatId
        if (resolvedChatId == 0L) {
            scope.launch {
                val msg = context.getString(R.string.download_unavailable)
                onError?.invoke(msg)
                reportDownloadFailed(fileName, msg)
            }
            return
        }
        telegramClient.send(TdApi.GetMessage(resolvedChatId, messageId)) { result ->
            if (result is TdApi.Message) {
                val tdFile = when (val content = result.content) {
                    is TdApi.MessageDocument -> content.document.document
                    is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
                    is TdApi.MessageVideo -> content.video.video
                    is TdApi.MessageAudio -> content.audio.audio
                    else -> null
                }
                if (tdFile == null) {
                    scope.launch {
                        val msg = context.getString(R.string.download_unavailable)
                        onError?.invoke(msg)
                        reportDownloadFailed(fileName, msg)
                    }
                    return@send
                }

                val fileId = tdFile.id
                val remoteUniqueId = tdFile.remote.uniqueId
                val expectedSize = if (tdFile.expectedSize > 0L) tdFile.expectedSize else tdFile.size

                if (fileId != 0) {
                    val existingLocalPath = tdFile.local.path
                    if (tdFile.local.isDownloadingCompleted && existingLocalPath.isNotEmpty() && java.io.File(existingLocalPath).exists()) {
                        scope.launch {
                            completedFilePathCache[remoteUniqueId] = existingLocalPath
                            driveDao.updateLocalPathByUniqueId(remoteUniqueId, existingLocalPath)
                        }
                    } else {
                        // Clear any stale cached path so the completed UpdateFile always flushes to Room.
                        completedFilePathCache.remove(remoteUniqueId)
                        transferRepository.trackPreviewDownload(fileId, remoteUniqueId, fileName, expectedSize)
                        userRequestedFileIds.add(fileId)
                        telegramClient.send(TdApi.DownloadFile(fileId, 32, 0, 0, false)) { dlResult ->
                            if (dlResult is TdApi.Error) {
                                scope.launch {
                                    val msg = dlResult.message ?: context.getString(R.string.download_unavailable)
                                    onError?.invoke(msg)
                                    reportDownloadFailed(fileName, msg)
                                }
                            }
                        }
                    }
                } else {
                    scope.launch {
                        val msg = context.getString(R.string.download_unavailable)
                        onError?.invoke(msg)
                        reportDownloadFailed(fileName, msg)
                    }
                }
            } else {
                // Deleted in Telegram or no access: say so instead of an endless spinner.
                scope.launch {
                    val msg = (result as? TdApi.Error)?.message ?: context.getString(R.string.download_unavailable)
                    onError?.invoke(msg)
                    reportDownloadFailed(fileName, msg)
                }
            }
        }
    }

    /**
     * Materializes a true 0-byte file in app cache for unencrypted [EMPTY0] files so Preview,
     * Open With, Android Share, and Save never expose Telegram's 1-byte placeholder.
     */
    fun ensureEmptyZeroPreviewFile(file: DriveItem.File): java.io.File {
        val safeName = com.awd.teledrive.core.utils.SafeFileName.of(file.name)
        val dir = java.io.File(context.cacheDir, "empty_preview_tmp/${file.parentChatId}_${file.id}")
        dir.mkdirs()
        val out = java.io.File(dir, safeName)
        if (!out.isFile || out.length() != 0L) {
            out.writeBytes(ByteArray(0))
        }
        return out
    }

    fun saveToPublicStorage(file: DriveItem.File) {
        if (file.isSplit && file.totalParts > 1) {
            // A big file in parts is saved as ONE joined file (every part, in order, size checked).
            downloadFile(file.id, file.parentChatId, file.name)
            return
        }
        val isEmptyZero = !file.isEncrypted && file.size == 0L && !file.isSplit
        val source = file.localPath?.let { java.io.File(it) }
        scope.launch(Dispatchers.IO) {
            try {
                if (isEmptyZero) {
                    val zero = ensureEmptyZeroPreviewFile(file)
                    check(transferRepository.saveToPublicDownloads(zero.absolutePath, file.name, file.createdAt))
                } else {
                    require(source != null && source.isFile)
                    val temp = if (file.isEncrypted) File.createTempFile("export-", ".tmp", context.cacheDir) else null
                    try {
                        if (temp != null) driveKeyRing.decryptFile(source, temp)
                        check(transferRepository.saveToPublicDownloads((temp ?: source).absolutePath, file.name, file.createdAt))
                    } finally { temp?.delete() }
                }
                scope.launch(Dispatchers.Main) { Toast.makeText(context, context.getString(R.string.save_success), Toast.LENGTH_SHORT).show() }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e("DriveRepo", "Could not save file", error)
                scope.launch(Dispatchers.Main) {
                    Toast.makeText(context, R.string.save_file_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun toggleStarred(item: DriveItem) {
        setStarred(listOf(item), !item.isStarred)
    }

    /** Stars or unstars items. Stars are kept in the cloud manifest, so they survive a reinstall and show on every phone. */
    fun setStarred(items: List<DriveItem>, starred: Boolean) {
        if (items.isEmpty()) return
        scope.launch {
            val now = System.currentTimeMillis()
            updateItemMarks { m ->
                items.forEach { item ->
                    val key = itemMarkKey(item)
                    m[key] = ItemMarksLogic.starred(m[key], starred, now)
                }
            }
            items.forEach { item -> driveDao.updateStarred(item.id, item.parentChatId, starred) }
            saveCloudManifest()
        }
    }

    fun renameItem(item: DriveItem, newName: String) {
        scope.launch {
            if (item is DriveItem.Folder) {
                if (item.isVirtual) {
                    val virtualId = item.virtualId ?: return@launch
                    val nowSec = System.currentTimeMillis() / 1000
                    saveLocalRename(virtualId, newName, nowSec)
                    val updatedFolder: VirtualFolder
                    val metaMsgId: Long?
                    synchronized(manifestLock) {
                        val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                        val existing = updatedFolders[virtualId]
                        updatedFolder = if (existing != null) {
                            existing.copy(name = newName, updatedAt = nowSec)
                        } else {
                            VirtualFolder(
                                id = virtualId,
                                name = newName,
                                parentId = item.virtualParentId ?: "0",
                                createdAt = nowSec,
                                type = "virtual_folder",
                                isSecure = item.isSecure,
                                updatedAt = nowSec
                            )
                        }
                        updatedFolders[virtualId] = updatedFolder
                        currentManifest = currentManifest.copy(
                            virtualFolders = updatedFolders,
                            updatedAt = nowSec
                        )
                        metaMsgId = currentManifest.folderMetadataIds[virtualId]
                        saveLocalManifest()
                    }
                    driveDao.renameItem(item.id, item.parentChatId, newName)
                    driveDao.renameVirtualFolderByVirtualId(virtualId, newName)
                    syncVirtualFoldersToDb()
                    saveCloudManifest()

                    // Update or create the distributed #TELEDRIVE_VFOLDER_DATA message in Saved Messages so it never reverts
                    if (savedMessagesChatId != 0L) {
                        val metaJson = json.encodeToString(updatedFolder)
                        val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
                        val formatted = TdApi.FormattedText(text, emptyArray())
                        if (metaMsgId != null && metaMsgId != 0L) {
                            telegramClient.send(
                                TdApi.EditMessageText(
                                    savedMessagesChatId,
                                    metaMsgId,
                                    null,
                                    TdApi.InputMessageText(formatted, null, true)
                                )
                            ) { editRes ->
                                if (editRes is TdApi.Error && !editRes.message.contains("MESSAGE_NOT_MODIFIED", ignoreCase = true)) {
                                    telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true))) { sendRes ->
                                        if (sendRes is TdApi.Message) {
                                            synchronized(manifestLock) {
                                                val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                                                updatedMetaIds[virtualId] = sendRes.id
                                                currentManifest = currentManifest.copy(folderMetadataIds = updatedMetaIds)
                                                saveLocalManifest()
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true))) { sendRes ->
                                if (sendRes is TdApi.Message) {
                                    synchronized(manifestLock) {
                                        val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                                        updatedMetaIds[virtualId] = sendRes.id
                                        currentManifest = currentManifest.copy(folderMetadataIds = updatedMetaIds)
                                        saveLocalManifest()
                                    }
                                }
                            }
                        }
                    }
                } else {
                    telegramClient.send(TdApi.SetChatTitle(item.telegramChatId, newName)) {}
                    driveDao.renameItem(item.id, item.parentChatId, newName)
                }
            } else if (item is DriveItem.File) {
                saveLocalFileRename(item.id, item.parentChatId, newName)
                driveDao.renameItem(item.id, item.parentChatId, newName)
                val normalizedChat = if (item.parentChatId == 0L) savedMessagesChatId else item.parentChatId
                synchronized(manifestLock) {
                    val updatedRenames = currentManifest.fileRenames.toMutableMap()
                    updatedRenames["${normalizedChat}_${item.id}"] = newName
                    currentManifest = currentManifest.copy(
                        fileRenames = updatedRenames,
                        updatedAt = maxOf(currentManifest.updatedAt, System.currentTimeMillis() / 1000)
                    )
                    saveLocalManifest()
                }
                saveCloudManifest()
                if (savedMessagesChatId != 0L && item.splitGroupId == null) {
                    sendFileMetadata(item.id, newName, item.virtualParentId, item.isEncrypted)
                }
                telegramClient.send(TdApi.GetMessage(item.parentChatId, item.id)) { result ->
                    if (result is TdApi.Message) {
                        val currentCaption = when (val content = result.content) {
                            is TdApi.MessageDocument -> content.caption.text
                            is TdApi.MessagePhoto -> content.caption.text
                            is TdApi.MessageVideo -> content.caption.text
                            is TdApi.MessageAudio -> content.caption.text
                            else -> ""
                        }
                        val newCaptionText = SplitCaption.renameCaption(currentCaption, newName)
                        telegramClient.send(TdApi.EditMessageCaption(item.parentChatId, item.id, null, TdApi.FormattedText(newCaptionText, emptyArray()), false)) { editResult ->
                            if (editResult is TdApi.Message) scope.launch { driveDao.renameItem(item.id, item.parentChatId, newName) }
                        }
                    }
                }
            }
        }
    }

    private fun traceDelete(stage: String, items: List<DriveItem>) {
        val files = items.filterIsInstance<DriveItem.File>()
        val folders = items.filterIsInstance<DriveItem.Folder>()
        CrashLog.record("$stage count=${items.size} folders=${items.size-files.size} photos=${files.count { it.mimeType.startsWith("image/") }} " +
            "videos=${files.count { it.mimeType.startsWith("video/") }} split=${files.count { it.isSplit }} " +
            "channel=${files.count { it.parentChatId != 0L && it.parentChatId != savedMessagesChatId } + folders.count { !it.isVirtual }} " +
            "virtual=${folders.count { it.isVirtual } + files.count { !it.virtualParentId.isNullOrEmpty() && it.virtualParentId != "0" }} state=${restoreStatus.value.javaClass.simpleName}")
    }

    fun moveToTrash(items: List<DriveItem>) {
        if (items.isEmpty()) return
        val itemKeys = items.map { itemMarkKey(it) }
        val acquiredKeys = ArrayList<String>(itemKeys.size)
        for (k in itemKeys) {
            if (inFlightDeleteKeys.add(k)) acquiredKeys.add(k)
        }
        if (acquiredKeys.isEmpty()) {
            _lastDeleteOutcome.value = DeleteOutcome(
                operation = "trash",
                kind = DeleteOutcomeKind.ALREADY_IN_PROGRESS,
                requestedCount = items.size,
                deletedCount = 0,
                failedCount = 0,
                reason = "Delete already in progress for selected items"
            )
            return
        }
        val now = System.currentTimeMillis()
        lastDeleteMutationAtMs = now
        val slot = accountDatabaseManager.activeSlotId.value
        scope.launch(Dispatchers.IO) {
            traceDelete("trash start", items)
            CrashLog.recordDurableDeleteStage(DeleteStageDiagnostics.formatBreadcrumb("trash_start", requested = items.size))
            try {
                trashMutex.withLock {
                    if (slot != accountDatabaseManager.activeSlotId.value) {
                        _lastDeleteOutcome.value = DeleteOutcome(
                            operation = "trash",
                            kind = DeleteOutcomeKind.ACCOUNT_CHANGED,
                            requestedCount = items.size,
                            deletedCount = 0,
                            failedCount = items.size,
                            reason = "Account changed before move to Trash"
                        )
                        return@launch
                    }
                    trashLocked(items, now, slot)
                }
                lastDeleteMutationAtMs = System.currentTimeMillis()
                CrashLog.recordDurableDeleteStage(DeleteStageDiagnostics.formatBreadcrumb("trash_done", requested = items.size, deleted = items.size))
                _lastDeleteOutcome.value = DeleteOutcome(
                    operation = "trash",
                    kind = DeleteOutcomeKind.SUCCESS,
                    requestedCount = items.size,
                    deletedCount = items.size,
                    failedCount = 0,
                    reason = "Moved to Trash (kept for 30 days)"
                )
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("DriveRepo", "Trash failed", e)
                CrashLog.recordDurableDeleteStage(DeleteStageDiagnostics.formatBreadcrumb("trash_err", requested = items.size, failed = items.size, extra = e.javaClass.simpleName))
                _lastDeleteOutcome.value = DeleteOutcome(
                    operation = "trash",
                    kind = DeleteOutcomeKind.PARTIAL,
                    requestedCount = items.size,
                    deletedCount = 0,
                    failedCount = items.size,
                    reason = "Could not move all items to Trash",
                    retryItems = items,
                    isPermanent = false
                )
            } finally {
                acquiredKeys.forEach { inFlightDeleteKeys.remove(it) }
            }
        }
    }

    private suspend fun trashLocked(items: List<DriveItem>, now: Long, slot: String) {
        val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()
        val slotSavedChatId = savedMessagesChatId
        val hasFolders = items.any { it is DriveItem.Folder }
        // A-04-partial: Use targeted queries (folders + affected subtrees/splits) instead of loading the entire drive table.
        val allDbFolders = if (hasFolders) driveDao.getAllFoldersIncludingTrashedSync() else emptyList()
        val virtualFoldersByChat = allDbFolders.asSequence()
            .filter { it.isVirtual && it.virtualId != null }
            .groupBy { it.parentChatId }

        val targetVirtualIds = LinkedHashSet<String>()
        val targetChatIds = LinkedHashSet<Long>()
        val splitGroupsByChatQuery = HashMap<Long, MutableSet<String>>()
        items.forEach { item ->
            when (item) {
                is DriveItem.File -> {
                    item.splitGroupId?.let { gid ->
                        splitGroupsByChatQuery.getOrPut(item.parentChatId) { LinkedHashSet() }.add(gid)
                    }
                }
                is DriveItem.Folder -> {
                    if (item.isCreating || (!item.isVirtual && item.telegramChatId == 0L)) return@forEach
                    if (item.isVirtual && item.virtualId != null) {
                        targetVirtualIds.addAll(collectDescendantVirtualIds(item.virtualId, allDbFolders))
                    } else {
                        targetChatIds.add(item.telegramChatId)
                    }
                }
            }
        }

        val filesBySplitGroup = HashMap<String, MutableList<DriveItemEntity>>()
        splitGroupsByChatQuery.forEach { (chatId, groups) ->
            groups.chunked(500).forEach { chunk ->
                driveDao.getSplitPartsByGroupsInChatSync(chatId, chunk).forEach { e ->
                    e.splitGroupId?.let { gid -> filesBySplitGroup.getOrPut(gid) { ArrayList() }.add(e) }
                }
            }
        }
        val filesByVirtualParent = HashMap<String, MutableList<DriveItemEntity>>()
        if (targetVirtualIds.isNotEmpty()) {
            targetVirtualIds.chunked(500).forEach { chunk ->
                driveDao.getFilesByVirtualParentsSync(chunk).forEach { e ->
                    filesByVirtualParent.getOrPut(e.virtualParentId ?: "0") { ArrayList() }.add(e)
                }
            }
        }
        val filesByChat = HashMap<Long, List<DriveItemEntity>>()
        targetChatIds.forEach { cid ->
            filesByChat[cid] = driveDao.getFilesByChatSync(cid)
        }

        val trashedFiles = HashMap<String, Long>(items.size * 2)
        val trashedFolders = HashMap<String, Long>()
        val idsByChat = HashMap<Long, MutableList<Long>>()
        val splitGroupsByChat = HashMap<Long, MutableList<String>>()
        val virtualIdsToTrash = LinkedHashSet<String>()
        val chatIdsToTrash = LinkedHashSet<Long>()

        fun addTrashedFileKey(chatId: Long, msgId: Long) {
            val normChat = if (chatId == 0L) slotSavedChatId else chatId
            trashedFiles["${normChat}_$msgId"] = now
            // A-03: NEVER emit bare messageId key for non-Saved channel files (prevents cross-chat collision).
            if (normChat == slotSavedChatId && normChat >= 0L) {
                trashedFiles[msgId.toString()] = now
            }
        }

        items.forEach { item ->
            when (item) {
                is DriveItem.File -> {
                    idsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.id)
                    if (item.splitGroupId != null) {
                        splitGroupsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.splitGroupId)
                        filesBySplitGroup[item.splitGroupId].orEmpty().forEach { part ->
                            addTrashedFileKey(part.parentChatId, part.id)
                        }
                    }
                    addTrashedFileKey(item.parentChatId, item.id)
                }
                is DriveItem.Folder -> {
                    if (item.isCreating || (!item.isVirtual && item.telegramChatId == 0L)) {
                        return@forEach
                    }
                    idsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.id)
                    if (item.isVirtual && item.virtualId != null) {
                        val descendantVirtualIds = collectDescendantVirtualIds(item.virtualId, allDbFolders)
                        descendantVirtualIds.forEach { vid ->
                            virtualIdsToTrash.add(vid)
                            trashedFolders[vid] = now
                            filesByVirtualParent[vid].orEmpty().forEach { childFile ->
                                addTrashedFileKey(childFile.parentChatId, childFile.id)
                            }
                        }
                    } else {
                        // A-02: Trashing a channel folder hides/marks it in manifest + Room ONLY (never calls DeleteChat).
                        chatIdsToTrash.add(item.telegramChatId)
                        trashedFolders[item.telegramChatId.toString()] = now
                        filesByChat[item.telegramChatId].orEmpty().forEach { childFile ->
                            addTrashedFileKey(childFile.parentChatId, childFile.id)
                        }
                        virtualFoldersByChat[item.telegramChatId].orEmpty().forEach { vfEntity ->
                            val vid = vfEntity.virtualId!!
                            virtualIdsToTrash.add(vid)
                            trashedFolders[vid] = now
                        }
                    }
                }
            }
        }

        // Single SQLite transaction so moving hundreds of files / multiple folders to Trash updates the UI in milliseconds.
        driveDao.batchUpdateTrashState(
            idsByChat = idsByChat,
            splitGroupsByChat = splitGroupsByChat,
            virtualIds = virtualIdsToTrash.toList(),
            chatIds = chatIdsToTrash.toList(),
            isTrashed = true,
            trashedAt = now
        )

        if (slot != accountDatabaseManager.activeSlotId.value) return
        val markKeys = LinkedHashSet<String>(trashedFiles.size + trashedFolders.size)
        trashedFiles.keys.forEach { k -> legacyFileKeyToMark(k)?.let { markKeys.add(it) } }
        trashedFolders.keys.forEach { k -> legacyFolderKeyToMark(k)?.let { markKeys.add(it) } }
        updateItemMarksDelta(markKeys) { _, existing ->
            ItemMarksLogic.trashed(existing, now)
        }
        saveCloudManifest(localAlreadySaved = true)
    }

    fun restoreFromTrash(items: List<DriveItem>) {
        if (items.isEmpty()) return
        val slot = activeSlot()
        scope.launch(Dispatchers.IO) {
            if (!cloudManifestLoaded) {
                _lastDeleteOutcome.value = DeleteOutcome(
                    operation = "restore",
                    kind = DeleteOutcomeKind.UNVERIFIED,
                    requestedCount = items.size,
                    deletedCount = 0,
                    failedCount = items.size,
                    reason = context.getString(R.string.sync_verifying_wait)
                )
                fetchCloudManifest()
                return@launch
            }
            CrashLog.record(DeleteStageDiagnostics.formatBreadcrumb("restore_start", requested = items.size))
            trashMutex.withLock {
                if (activeSlot() == slot && cloudManifestLoaded) restoreLocked(items, slot)
            }
            CrashLog.record(DeleteStageDiagnostics.formatBreadcrumb("restore_done", requested = items.size, deleted = items.size))
        }
    }

    private suspend fun restoreLocked(items: List<DriveItem>, slot: String) {
        val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()
        val slotSavedChatId = savedMessagesChatId
        // A-04-partial: Use targeted queries instead of driveDao.getAllItemsSync().
        val allDbFolders = driveDao.getAllFoldersIncludingTrashedSync()
        val allVirtualFoldersById = allDbFolders.filter { it.isVirtual && it.virtualId != null }.associateBy { it.virtualId!! }
        val virtualFoldersByChat = allDbFolders.asSequence()
            .filter { it.isVirtual && it.virtualId != null }
            .groupBy { it.parentChatId }

        val targetVirtualIds = LinkedHashSet<String>()
        val targetChatIds = LinkedHashSet<Long>()
        val splitGroupsByChatQuery = HashMap<Long, MutableSet<String>>()
        items.forEach { item ->
            when (item) {
                is DriveItem.File -> {
                    item.splitGroupId?.let { gid ->
                        splitGroupsByChatQuery.getOrPut(item.parentChatId) { LinkedHashSet() }.add(gid)
                    }
                }
                is DriveItem.Folder -> {
                    if (item.isVirtual && item.virtualId != null) {
                        targetVirtualIds.addAll(collectDescendantVirtualIds(item.virtualId, allDbFolders))
                    } else if (item.telegramChatId != 0L) {
                        targetChatIds.add(item.telegramChatId)
                    }
                }
            }
        }

        val filesBySplitGroup = HashMap<String, MutableList<DriveItemEntity>>()
        splitGroupsByChatQuery.forEach { (chatId, groups) ->
            groups.chunked(500).forEach { chunk ->
                driveDao.getSplitPartsByGroupsInChatSync(chatId, chunk).forEach { e ->
                    e.splitGroupId?.let { gid -> filesBySplitGroup.getOrPut(gid) { ArrayList() }.add(e) }
                }
            }
        }
        val filesByVirtualParent = HashMap<String, MutableList<DriveItemEntity>>()
        if (targetVirtualIds.isNotEmpty()) {
            targetVirtualIds.chunked(500).forEach { chunk ->
                driveDao.getFilesByVirtualParentsSync(chunk).forEach { e ->
                    filesByVirtualParent.getOrPut(e.virtualParentId ?: "0") { ArrayList() }.add(e)
                }
            }
        }
        val filesByChat = HashMap<Long, List<DriveItemEntity>>()
        targetChatIds.forEach { cid ->
            filesByChat[cid] = driveDao.getFilesByChatSync(cid)
        }

        val restoredFileKeys = HashSet<String>(items.size * 2)
        val restoredFolderKeys = HashSet<String>()
        val idsByChat = HashMap<Long, MutableList<Long>>()
        val splitGroupsByChat = HashMap<Long, MutableList<String>>()
        val virtualIdsToRestore = LinkedHashSet<String>()
        val chatIdsToRestore = LinkedHashSet<Long>()
        val orphanRootFiles = ArrayList<Pair<Long, Long>>()

        fun addRestoredFileKey(chatId: Long, msgId: Long) {
            val normChat = if (chatId == 0L) slotSavedChatId else chatId
            restoredFileKeys.add("${normChat}_$msgId")
            // A-03: Only emit bare messageId key for Saved Messages files.
            if (normChat == slotSavedChatId && normChat >= 0L) {
                restoredFileKeys.add(msgId.toString())
            }
        }

        fun collectAncestorFolders(parentChatId: Long, virtualParentId: String?) {
            if (parentChatId != 0L && parentChatId != savedMessagesChatId) {
                idsByChat.getOrPut(savedMessagesChatId) { ArrayList() }.add(parentChatId)
                restoredFolderKeys.add(parentChatId.toString())
            }
            var curVf = virtualParentId ?: "0"
            val visited = mutableSetOf<String>()
            var depth = 0
            while (curVf.isNotEmpty() && curVf != "0" && curVf.startsWith("vf_") && depth < 100 && visited.add(curVf)) {
                virtualIdsToRestore.add(curVf)
                restoredFolderKeys.add(curVf)
                val manifestVf = currentManifest.virtualFolders[curVf]
                val dbVf = allVirtualFoldersById[curVf]
                curVf = manifestVf?.parentId ?: dbVf?.virtualParentId ?: "0"
                depth++
            }
        }

        items.forEach { item ->
            when (item) {
                is DriveItem.File -> {
                    idsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.id)
                    if (item.splitGroupId != null) {
                        splitGroupsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.splitGroupId)
                        filesBySplitGroup[item.splitGroupId].orEmpty().forEach { part ->
                            addRestoredFileKey(part.parentChatId, part.id)
                        }
                    }
                    addRestoredFileKey(item.parentChatId, item.id)

                    val vPid = item.virtualParentId
                    if (!vPid.isNullOrEmpty() && vPid != "0" && vPid.startsWith("vf_")) {
                        val folderExists = currentManifest.virtualFolders.containsKey(vPid) || allVirtualFoldersById.containsKey(vPid)
                        if (!folderExists || currentManifest.deletedFolderIds.containsKey(vPid)) {
                            // Parent virtual folder was permanently deleted; restore file to root My Drive
                            orphanRootFiles.add(item.id to item.parentChatId)
                        } else {
                            collectAncestorFolders(item.parentChatId, vPid)
                        }
                    } else {
                        collectAncestorFolders(item.parentChatId, null)
                    }
                }
                is DriveItem.Folder -> {
                    idsByChat.getOrPut(item.parentChatId) { ArrayList() }.add(item.id)
                    if (item.isVirtual && item.virtualId != null) {
                        val descendantVirtualIds = collectDescendantVirtualIds(item.virtualId, allDbFolders)
                        descendantVirtualIds.forEach { vid ->
                            virtualIdsToRestore.add(vid)
                            restoredFolderKeys.add(vid)
                            filesByVirtualParent[vid].orEmpty().forEach { childFile ->
                                addRestoredFileKey(childFile.parentChatId, childFile.id)
                            }
                        }
                        collectAncestorFolders(item.parentChatId, item.virtualParentId)
                    } else {
                        chatIdsToRestore.add(item.telegramChatId)
                        restoredFolderKeys.add(item.telegramChatId.toString())
                        filesByChat[item.telegramChatId].orEmpty().forEach { childFile ->
                            addRestoredFileKey(childFile.parentChatId, childFile.id)
                        }
                        virtualFoldersByChat[item.telegramChatId].orEmpty().forEach { vfEntity ->
                            val vid = vfEntity.virtualId!!
                            virtualIdsToRestore.add(vid)
                            restoredFolderKeys.add(vid)
                        }
                    }
                }
            }
        }

        if (!cloudManifestLoaded || slot != activeSlot()) return
        driveDao.batchUpdateTrashState(
            idsByChat = idsByChat,
            splitGroupsByChat = splitGroupsByChat,
            virtualIds = virtualIdsToRestore.toList(),
            chatIds = chatIdsToRestore.toList(),
            isTrashed = false,
            trashedAt = null
        )

        if (slot != activeSlot()) return
        val restoredAt = System.currentTimeMillis()
        if (orphanRootFiles.isNotEmpty()) {
            orphanRootFiles.forEach { (msgId, chatId) ->
                driveDao.updateVirtualParentInChat(msgId, chatId, "0")
                saveLocalFileVirtualParent(msgId, chatId, "0")
            }
            synchronized(manifestLock) {
                val updatedMappings = currentManifest.fileMappings.toMutableMap()
                orphanRootFiles.forEach { (msgId, _) -> updatedMappings[msgId.toString()] = "0" }
                currentManifest = currentManifest.copy(fileMappings = updatedMappings)
            }
        }
        val orphanKeys = HashSet<String>(orphanRootFiles.size)
        orphanRootFiles.forEach { (msgId, chatId) -> orphanKeys.add(fileMarkKey(chatId, msgId)) }
        val restoreKeys = LinkedHashSet<String>(orphanKeys.size + restoredFileKeys.size + restoredFolderKeys.size)
        restoreKeys.addAll(orphanKeys)
        restoredFileKeys.forEach { k -> legacyFileKeyToMark(k)?.let { restoreKeys.add(it) } }
        restoredFolderKeys.forEach { k -> legacyFolderKeyToMark(k)?.let { restoreKeys.add(it) } }
        updateItemMarksDelta(restoreKeys) { key, existing ->
            var cur = existing
            if (key in orphanKeys) {
                cur = ItemMarksLogic.placed(cur, "0", restoredAt)
            }
            if (cur != null) {
                cur = ItemMarksLogic.restored(cur, restoredAt)
            }
            cur
        }
        saveCloudManifest(localAlreadySaved = true)
    }

    fun emptyTrash() {
        val slot = accountDatabaseManager.activeSlotId.value
        if (!inFlightDeleteKeys.add("__empty_trash__$slot")) {
            _lastDeleteOutcome.value = DeleteOutcome(
                operation = "empty_trash",
                kind = DeleteOutcomeKind.ALREADY_IN_PROGRESS,
                requestedCount = 0,
                deletedCount = 0,
                failedCount = 0,
                reason = "Empty Trash is already running",
                isPermanent = true
            )
            return
        }
        lastDeleteMutationAtMs = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            try {
                if (!cloudManifestLoaded) {
                    _lastDeleteOutcome.value = DeleteOutcome(
                        operation = "empty_trash",
                        kind = DeleteOutcomeKind.UNVERIFIED,
                        requestedCount = 0,
                        deletedCount = 0,
                        failedCount = 0,
                        reason = context.getString(R.string.sync_verifying_wait),
                        isPermanent = true
                    )
                    fetchCloudManifest()
                    return@launch
                }
                val dao = accountDatabaseManager.getDatabase(slot).driveDao()
                val trashedEntities = loadTrashedItemsPaged(dao)
                if (trashedEntities.isEmpty()) return@launch
                CrashLog.recordDurableDeleteStage(
                    DeleteStageDiagnostics.formatBreadcrumb("empty_trash_load", requested = trashedEntities.size)
                )
                val items = trashedEntities.map { mapEntityToDriveItem(it, emptyList(), emptyList()) }
                permanentlyDeleteItemsInternal(items, slot, operationName = "empty_trash")
            } finally {
                inFlightDeleteKeys.remove("__empty_trash__$slot")
            }
        }
    }

    suspend fun purgeExpiredTrashItems() {
        val slot = accountDatabaseManager.activeSlotId.value
        try {
            // Never before the cloud manifest was read in this run: another phone may have restored
            // the item, and a local copy that failed to load must not delete anything.
            if (!cloudManifestLoaded) return
            val cutoff = System.currentTimeMillis() - TRASH_RETENTION_MS
            val items = currentItems()
            // Only what a user put in the trash with this version (with its own time) is deleted
            // automatically. Entries taken over from older versions stay until the user deletes them.
            val dao = accountDatabaseManager.getDatabase(slot).driveDao()
            val expiredEntities = loadExpiredTrashedItemsPaged(dao, cutoff).filter { e ->
                val key = entityMarkKey(e) ?: return@filter false
                ItemMarksLogic.autoDeleteDue(items[key], cutoff)
            }
            if (expiredEntities.isNotEmpty()) {
                val expiredItems = expiredEntities.map { mapEntityToDriveItem(it, emptyList(), emptyList()) }
                permanentlyDeleteItems(expiredItems, slot)
            }
        } catch (e: Exception) {
            Log.e("DriveRepo", "Error purging expired trash items: ${e.message}")
        }
    }

    private suspend fun copyToOfflineStorage(messageId: Long, chatId: Long, sourcePath: String): String? {
        return try {
            val src = File(sourcePath)
            if (!src.exists()) return null
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val entity = driveDao.getItemById(messageId, chatId)
            val safeName = com.awd.teledrive.core.utils.SafeFileName.of(entity?.name ?: src.name)
            val offlineDir = File(context.filesDir, "offline_files/$slot").apply { mkdirs() }
            val destFile = File(offlineDir, "off_${chatId}_${messageId}_$safeName")
            if (entity != null && !entity.isEncrypted && entity.size == 0L && src.length() <= 1L) {
                destFile.writeBytes(ByteArray(0))
            } else {
                src.copyTo(destFile, overwrite = true)
            }
            offlineFileExistsCache.remove(destFile.absolutePath)
            driveDao.updateOfflineState(messageId, chatId, true, destFile.absolutePath)
            destFile.absolutePath
        } catch (e: Exception) {
            Log.e("DriveRepo", "Failed to copy to offline storage: ${e.message}")
            null
        }
    }

    private suspend fun createEmptyOfflineFile(messageId: Long, chatId: Long, fileName: String): String? {
        return try {
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val safeName = com.awd.teledrive.core.utils.SafeFileName.of(fileName)
            val offlineDir = File(context.filesDir, "offline_files/$slot").apply { mkdirs() }
            val destFile = File(offlineDir, "off_${chatId}_${messageId}_$safeName")
            destFile.writeBytes(ByteArray(0))
            offlineFileExistsCache.remove(destFile.absolutePath)
            driveDao.updateOfflineState(messageId, chatId, true, destFile.absolutePath)
            destFile.absolutePath
        } catch (e: Exception) {
            Log.e("DriveRepo", "Failed to create empty offline file: ${e.message}")
            null
        }
    }

    private fun makeSplitOffline(file: DriveItem.File) {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        scope.launch(Dispatchers.IO) {
            val key = "offline_join_${file.parentChatId}_${file.id}"
            transferRepository.addTransfer(0, key, file.name, true, file.size, status = TransferRepository.Status.DOWNLOADING)
            try {
                val joined = joinSplitToCache(file) { p ->
                    transferRepository.updateTransferManual(key, p.coerceIn(0f, 0.99f), TransferRepository.Status.DOWNLOADING, throttled = true)
                }
                if (accountDatabaseManager.activeSlotId.value.ifBlank { "default" } != slot) {
                    joined.delete()
                    return@launch
                }
                val offlineDir = File(context.filesDir, "offline_files/$slot").apply { mkdirs() }
                val safeName = com.awd.teledrive.core.utils.SafeFileName.of(file.name)
                val dest = File(offlineDir, "off_${file.parentChatId}_${file.id}_$safeName")
                dest.delete()
                // Same disk: a rename moves the joined copy without needing its size again.
                if (!joined.renameTo(dest)) {
                    joined.copyTo(dest, overwrite = true)
                    joined.delete()
                }
                offlineFileExistsCache.remove(dest.absolutePath)
                accountDatabaseManager.getDatabase(slot).driveDao().updateOfflineState(file.id, file.parentChatId, true, dest.absolutePath)
                transferRepository.updateTransferManual(key, 1f, TransferRepository.Status.COMPLETED)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DriveRepo", "Could not keep ${file.name} offline", e)
                transferRepository.updateTransferManual(key, 0f, TransferRepository.Status.FAILED + ": " + (e.message ?: "error"))
            }
        }
    }

    /**
     * Collects targeted folders and files for offline subtree estimation/toggle without loading the
     * entire `drive_items` table (`getAllItemsSync()`, A-04).
     */
    private suspend fun loadTargetedOfflineSubtreeData(
        items: List<DriveItem>,
        dao: DriveDao
    ): Pair<List<DriveItemEntity>, List<DriveItemEntity>> {
        val hasFolders = items.any { it is DriveItem.Folder }
        if (!hasFolders) return emptyList<DriveItemEntity>() to emptyList()
        val allFolders = dao.getAllFoldersIncludingTrashedSync().filter { !it.isTrashed && !it.isSecure }
        val targetVirtualIds = LinkedHashSet<String>()
        val targetChatIds = LinkedHashSet<Long>()
        items.filterIsInstance<DriveItem.Folder>().forEach { folder ->
            if (folder.isVirtual && !folder.virtualId.isNullOrBlank()) {
                targetVirtualIds.addAll(collectDescendantVirtualIds(folder.virtualId, allFolders))
            } else if (folder.telegramChatId != 0L) {
                targetChatIds.add(folder.telegramChatId)
            }
        }
        val files = ArrayList<DriveItemEntity>()
        targetChatIds.forEach { cid ->
            files.addAll(dao.getActiveHeadFilesByChatSync(cid))
        }
        if (targetVirtualIds.isNotEmpty()) {
            targetVirtualIds.chunked(500).forEach { chunk ->
                files.addAll(dao.getActiveHeadFilesByVirtualParentsSync(chunk))
            }
        }
        return allFolders to files.distinctBy { "${it.parentChatId}_${it.id}" }
    }

    /**
     * Estimates how many files and total bytes will be downloaded to keep [items] (and any
     * selected folders' subtrees) available offline. Used to warn before huge offline downloads.
     */
    suspend fun estimateOfflineDownloadBytes(items: List<DriveItem>): Pair<Int, Long> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (items.isEmpty()) return@withContext 0 to 0L
            val files = ArrayList<DriveItem.File>()
            val (allFolders, allFiles) = loadTargetedOfflineSubtreeData(items, driveDao)

            items.forEach { item ->
                when (item) {
                    is DriveItem.File -> files.add(item)
                    is DriveItem.Folder -> {
                        val subtree = OfflineHierarchyHelper.collectSubtree(item, allFolders, allFiles)
                        subtree.files.forEach { childFile ->
                            (mapEntityToDriveItem(childFile, emptyList(), emptyList()) as? DriveItem.File)?.let {
                                files.add(it)
                            }
                        }
                    }
                }
            }
            val unique = files.distinctBy { "${it.parentChatId}_${it.id}" }
                .filter { f -> !(f.isOffline && !f.offlinePath.isNullOrBlank() && File(f.offlinePath).exists()) }
            val totalBytes = unique.sumOf { it.size.coerceAtLeast(0L) }
            unique.size to totalBytes
        }

    fun setItemsOfflineAvailable(items: List<DriveItem>, makeOffline: Boolean) {
        if (items.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val filesToProcess = mutableListOf<DriveItem.File>()
            val (allFolders, allFiles) = loadTargetedOfflineSubtreeData(items, driveDao)

            items.forEach { item ->
                when (item) {
                    is DriveItem.File -> filesToProcess.add(item)
                    is DriveItem.Folder -> {
                        val subtree = OfflineHierarchyHelper.collectSubtree(item, allFolders, allFiles)
                        if (item.isVirtual && !item.virtualId.isNullOrBlank()) {
                            driveDao.updateVirtualFolderOfflineState(item.virtualId, makeOffline)
                        } else {
                            driveDao.updateOfflineState(item.id, item.parentChatId, makeOffline, null)
                        }
                        subtree.folders.forEach { childFolder ->
                            if (childFolder.isVirtual && !childFolder.virtualId.isNullOrBlank()) {
                                driveDao.updateVirtualFolderOfflineState(childFolder.virtualId, makeOffline)
                            } else {
                                driveDao.updateOfflineState(childFolder.id, childFolder.parentChatId, makeOffline, null)
                            }
                        }
                        subtree.files.forEach { childFile ->
                            (mapEntityToDriveItem(childFile, emptyList(), emptyList()) as? DriveItem.File)?.let {
                                filesToProcess.add(it)
                            }
                        }
                    }
                }
            }

            filesToProcess.distinctBy { "${it.parentChatId}_${it.id}" }.forEach { file ->
                if (!makeOffline) {
                    try {
                        file.offlinePath?.let { path ->
                            File(path).delete()
                            offlineFileExistsCache.remove(path)
                        }
                    } catch (_: Exception) {}
                    driveDao.updateOfflineState(file.id, file.parentChatId, false, null)
                } else if (!file.isEncrypted && file.size == 0L && file.totalParts <= 1) {
                    createEmptyOfflineFile(file.id, file.parentChatId, file.name)
                } else if (file.isSplit && file.totalParts > 1) {
                    if (file.splitIncomplete || file.isSplitUploadPending) return@forEach
                    // A big file is kept offline as ONE joined file, never as its first part.
                    makeSplitOffline(file)
                } else {
                    val existingLocal = file.localPath?.let { File(it) }?.takeIf { it.exists() }
                    if (existingLocal != null) {
                        copyToOfflineStorage(file.id, file.parentChatId, existingLocal.absolutePath)
                    } else {
                        driveDao.updateOfflineState(file.id, file.parentChatId, true, null)
                        telegramClient.send(TdApi.GetMessage(file.parentChatId, file.id)) { result ->
                            if (result is TdApi.Message) {
                                val tdFile = when (val content = result.content) {
                                    is TdApi.MessageDocument -> content.document.document
                                    is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
                                    is TdApi.MessageVideo -> content.video.video
                                    is TdApi.MessageAudio -> content.audio.audio
                                    else -> null
                                } ?: return@send
                                val localPath = tdFile.local.path
                                if (tdFile.local.isDownloadingCompleted && localPath.isNotEmpty() && File(localPath).exists()) {
                                    scope.launch {
                                        driveDao.updateLocalPathByUniqueId(tdFile.remote.uniqueId, localPath)
                                        copyToOfflineStorage(file.id, file.parentChatId, localPath)
                                    }
                                } else if (tdFile.id != 0) {
                                    pendingOfflineDownloads[tdFile.remote.uniqueId] = Pair(file.id, file.parentChatId)
                                    val expectedSize = if (tdFile.expectedSize > 0L) tdFile.expectedSize else tdFile.size
                                    transferRepository.trackPreviewDownload(tdFile.id, tdFile.remote.uniqueId, file.name, expectedSize)
                                    userRequestedFileIds.add(tdFile.id)
                                    telegramClient.send(TdApi.DownloadFile(tdFile.id, 32, 0, 0, false))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Checks whether the active Telegram account owns or has delete permission for channel [chatId]
     * before calling [TdApi.DeleteChat]. Returns `true` if allowed, `false` if Telegram explicitly
     * indicates the user is not the creator/authorized deleter, or `null` if chat info timed out.
     */
    private suspend fun checkChannelDeletePermission(slot: String, chatId: Long): Boolean? {
        val chat = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
            sendForAccount(slot, TdApi.GetChat(chatId))
        } as? TdApi.Chat ?: return null
        val type = chat.type
        if (type is TdApi.ChatTypeSupergroup) {
            val sg = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                sendForAccount(slot, TdApi.GetSupergroup(type.supergroupId))
            } as? TdApi.Supergroup ?: return null
            return sg.status is TdApi.ChatMemberStatusCreator
        }
        if (type is TdApi.ChatTypeBasicGroup) {
            val bg = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                sendForAccount(slot, TdApi.GetBasicGroup(type.basicGroupId))
            } as? TdApi.BasicGroup ?: return null
            return bg.status is TdApi.ChatMemberStatusCreator
        }
        return true
    }

    /**
     * Deletes items for good. A file, folder or chat leaves the app (database, manifest, marks) only
     * after Telegram confirmed the delete. Whatever Telegram refused or did not answer stays in the
     * trash, so the app never shows something as gone that is still in the cloud.
     */
    fun permanentlyDeleteItems(items: List<DriveItem>, slot: String = accountDatabaseManager.activeSlotId.value) {
        if (items.isEmpty()) return
        val itemKeys = items.map { itemMarkKey(it) }
        val acquiredKeys = ArrayList<String>(itemKeys.size)
        for (k in itemKeys) {
            if (inFlightDeleteKeys.add(k)) acquiredKeys.add(k)
        }
        if (acquiredKeys.isEmpty()) {
            _lastDeleteOutcome.value = DeleteOutcome(
                operation = "permanent_delete",
                kind = DeleteOutcomeKind.ALREADY_IN_PROGRESS,
                requestedCount = items.size,
                deletedCount = 0,
                failedCount = 0,
                reason = "Delete already in progress",
                isPermanent = true
            )
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                permanentlyDeleteItemsInternal(items, slot, operationName = "permanent_delete")
            } finally {
                acquiredKeys.forEach { inFlightDeleteKeys.remove(it) }
            }
        }
    }

    private suspend fun permanentlyDeleteItemsInternal(
        items: List<DriveItem>,
        slot: String,
        operationName: String
    ) {
        traceDelete("permanent delete", items)
        lastDeleteMutationAtMs = System.currentTimeMillis()
        CrashLog.recordDurableDeleteStage(
            DeleteStageDiagnostics.formatBreadcrumb("perm_start", requested = items.size, extra = operationName)
        )
        if (!cloudManifestLoaded) {
            _lastDeleteOutcome.value = DeleteOutcome(
                operation = operationName,
                kind = DeleteOutcomeKind.UNVERIFIED,
                requestedCount = items.size,
                deletedCount = 0,
                failedCount = items.size,
                reason = context.getString(R.string.sync_verifying_wait),
                retryItems = items,
                isPermanent = true
            )
            fetchCloudManifest()
            return
        }
        if (!tdConnectionReady) {
            _lastDeleteOutcome.value = DeleteOutcome(
                operation = operationName,
                kind = DeleteOutcomeKind.OFFLINE,
                requestedCount = items.size,
                deletedCount = 0,
                failedCount = items.size,
                reason = "Telegram is offline — reconnect to delete permanently",
                retryItems = items,
                isPermanent = true
            )
            return
        }

        trashMutex.withLock {
            val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()
            if (accountDatabaseManager.activeSlotId.value != slot) {
                _lastDeleteOutcome.value = DeleteOutcome(
                    operation = operationName,
                    kind = DeleteOutcomeKind.ACCOUNT_CHANGED,
                    requestedCount = items.size,
                    deletedCount = 0,
                    failedCount = items.size,
                    reason = "Account changed during delete",
                    isPermanent = true
                )
                return@withLock
            }

            var deletedCount = 0
            var failedCount = 0
            var anyManifestChanged = false
            val permissionDeniedChannels = ArrayList<String>()
            val retryItems = ArrayList<DriveItem>()

            // G1 Option A: Process permanent file deletes in bounded 250-item chunks, committing
            // confirmed Room + local manifest progress after EACH chunk so 2,964-item Empty Trash
            // stays bounded in memory and preserves durable progress if interrupted.
            val selected = items.filterIsInstance<DriveItem.File>()
            val fileChunks = selected.chunked(EMPTY_TRASH_CHUNK_SIZE)
            try {
                for ((chunkIdx, fileChunk) in fileChunks.withIndex()) {
                    if (accountDatabaseManager.activeSlotId.value != slot) break
                    val rowsByChatAndGroup = loadSplitRowsForDelete(driveDao, fileChunk)
                    val chunkDeletedFiles = ArrayList<DeletedFile>(fileChunk.size)
                    val groupedByChat = fileChunk.groupBy { it.parentChatId }
                    for ((chat, files) in groupedByChat) {
                        if (accountDatabaseManager.activeSlotId.value != slot) break
                        val singles = files.filter { it.splitGroupId == null }
                        val gone = deleteMessagesConfirmed(slot, chat, singles.map { it.id })
                        for (f in singles) {
                            if (f.id in gone) {
                                f.offlinePath?.let { runCatching { File(it).delete() } }
                                chunkDeletedFiles += DeletedFile(f.id, chat, null, f.remoteUniqueId)
                                deletedCount++
                            } else {
                                failedCount++
                                retryItems.add(f)
                            }
                        }
                        for ((group, members) in files.filter { it.splitGroupId != null }.groupBy { it.splitGroupId!! }) {
                            if (accountDatabaseManager.activeSlotId.value != slot) break
                            val parts = rowsByChatAndGroup[chat to group].orEmpty()
                            val found = splitMessageIds(slot, chat, group, parts)
                            if (found != null && deleteSplitMessages(slot, chat, found.first, found.second)) {
                                val ids = found.second
                                members.forEach { it.offlinePath?.let { path -> runCatching { File(path).delete() } } }
                                val firstUnique = members.firstOrNull()?.remoteUniqueId.orEmpty()
                                ids.forEach { chunkDeletedFiles += DeletedFile(it, chat, group, firstUnique) }
                                deletedCount++
                            } else {
                                failedCount++
                                retryItems.addAll(members)
                            }
                        }
                    }
                    if (chunkDeletedFiles.isNotEmpty() && accountDatabaseManager.activeSlotId.value == slot) {
                        forgetDeletedFiles(slot, chunkDeletedFiles, scheduleCloudSave = false)
                        anyManifestChanged = true
                        lastDeleteMutationAtMs = System.currentTimeMillis()
                    }
                    if (fileChunks.size > 1 || fileChunk.size >= 100) {
                        CrashLog.recordDurableDeleteStage(
                            DeleteStageDiagnostics.formatBreadcrumb(
                                "perm_chunk",
                                requested = selected.size,
                                deleted = deletedCount,
                                failed = failedCount,
                                chunkIndex = chunkIdx + 1,
                                chunkTotal = fileChunks.size
                            )
                        )
                    }
                    kotlinx.coroutines.yield()
                }
                if (accountDatabaseManager.activeSlotId.value != slot) return@withLock

                // A-02: Permanent channel folder deletion checks creator rights before DeleteChat.
                val physicalFolders = items.filterIsInstance<DriveItem.Folder>()
                    .filter { !it.isVirtual && !it.isCreating && it.telegramChatId != 0L }
                val deletedPhysicalChatIds = ArrayList<Long>()
                for (folder in physicalFolders) {
                    val canDelete = checkChannelDeletePermission(slot, folder.telegramChatId)
                    if (accountDatabaseManager.activeSlotId.value != slot) break
                    if (canDelete == false) {
                        Log.w("DriveRepo", "Channel folder delete denied (not creator): ${folder.telegramChatId}")
                        permissionDeniedChannels.add(folder.name)
                        failedCount++
                        continue
                    }
                    val answer = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, TdApi.DeleteChat(folder.telegramChatId)) }
                    if (accountDatabaseManager.activeSlotId.value != slot) break
                    if (answer !is TdApi.Ok) {
                        val err = answer as? TdApi.Error
                        val isPermErr = err != null && (err.code == 403 || err.message.contains("ADMIN", ignoreCase = true) ||
                            err.message.contains("RIGHT", ignoreCase = true) || err.message.contains("CREATOR", ignoreCase = true))
                        if (isPermErr) {
                            permissionDeniedChannels.add(folder.name)
                        } else {
                            retryItems.add(folder)
                        }
                        Log.w("DriveRepo", "Folder delete not confirmed by Telegram: $answer")
                        failedCount++
                        continue
                    }
                    deletedCount++
                    deletedPhysicalChatIds.add(folder.telegramChatId)
                    driveDao.deleteItemsByChat(folder.telegramChatId)
                    driveDao.deleteItemCompletely(folder.telegramChatId, folder.parentChatId)
                }
                if (deletedPhysicalChatIds.isNotEmpty() && accountDatabaseManager.activeSlotId.value == slot) {
                    val keysToRemove = LinkedHashSet<String>()
                    val curItems = synchronized(manifestLock) { currentItems() }
                    deletedPhysicalChatIds.forEach { cid ->
                        keysToRemove.add(ItemMarksLogic.chatKey(cid))
                        val prefix = "${ItemMarksLogic.FILE}${cid}_"
                        curItems.keys.forEach { k -> if (k.startsWith(prefix)) keysToRemove.add(k) }
                    }
                    updateItemMarksDelta(keysToRemove) { _, _ -> null }
                    anyManifestChanged = true
                    lastDeleteMutationAtMs = System.currentTimeMillis()
                }

                val virtualFolders = items.filterIsInstance<DriveItem.Folder>().filter { it.isVirtual }
                for (folder in virtualFolders) {
                    if (accountDatabaseManager.activeSlotId.value != slot) break
                    val vid = folder.virtualId
                    val ok = if (vid != null) deleteVirtualFolderIterative(slot, vid) else false
                    if (ok) {
                        deletedCount++
                        anyManifestChanged = true
                        lastDeleteMutationAtMs = System.currentTimeMillis()
                    } else {
                        failedCount++
                        retryItems.add(folder)
                    }
                }
            } finally {
                if (anyManifestChanged && accountDatabaseManager.activeSlotId.value == slot) {
                    saveCloudManifest(localAlreadySaved = true)
                }
            }

            if (accountDatabaseManager.activeSlotId.value != slot) return@withLock

            val kind = when {
                failedCount == 0 -> DeleteOutcomeKind.SUCCESS
                deletedCount == 0 && permissionDeniedChannels.isNotEmpty() -> DeleteOutcomeKind.PERMISSION_DENIED
                !tdConnectionReady -> DeleteOutcomeKind.OFFLINE
                else -> DeleteOutcomeKind.PARTIAL
            }
            val reason = when {
                kind == DeleteOutcomeKind.SUCCESS ->
                    if (deletedCount == 1) "Deleted permanently" else "Deleted $deletedCount items permanently"
                permissionDeniedChannels.isNotEmpty() ->
                    "Cannot delete channel folder(s): ${permissionDeniedChannels.joinToString()} (creator permission required)"
                !tdConnectionReady ->
                    "Offline: $failedCount item(s) could not be confirmed by Telegram"
                else ->
                    context.getString(R.string.delete_not_confirmed, failedCount)
            }
            val outcome = DeleteOutcome(
                operation = operationName,
                kind = kind,
                requestedCount = items.size,
                deletedCount = deletedCount,
                failedCount = failedCount,
                reason = reason,
                permissionDeniedChannels = permissionDeniedChannels,
                retryItems = retryItems,
                isPermanent = true
            )
            _lastDeleteOutcome.value = outcome
            CrashLog.recordDurableDeleteStage(
                DeleteStageDiagnostics.formatBreadcrumb(
                    "perm_end",
                    requested = items.size,
                    deleted = deletedCount,
                    failed = failedCount,
                    extra = "kind=${kind.name} permDenied=${permissionDeniedChannels.size}"
                )
            )
        }
    }

    private suspend fun loadSplitRowsForDelete(
        driveDao: DriveDao,
        selected: List<DriveItem.File>
    ): Map<Pair<Long, String>, List<DriveItemEntity>> {
        val rowsByChatAndGroup = HashMap<Pair<Long, String>, List<DriveItemEntity>>()
        selected.filter { it.splitGroupId != null }.groupBy { it.parentChatId }.forEach { (chat, grpFiles) ->
            val grps = grpFiles.mapNotNull { it.splitGroupId }.distinct()
            grps.chunked(500).forEach { chunk ->
                driveDao.getSplitPartsByGroupsInChatSync(chat, chunk)
                    .groupBy { it.splitGroupId.orEmpty() }
                    .forEach { (g, list) -> rowsByChatAndGroup[chat to g] = list }
            }
        }
        return rowsByChatAndGroup
    }

    /**
     * Every message of a split file in [chatId] (head id, all ids): database rows and the manifest,
     * plus a Telegram search for the group id when some parts are unknown on this phone. A file
     * whose missing parts Telegram no longer has is broken; what is left of it may then be deleted
     * (before, such a file stayed in the trash for ever). Null when Telegram did not answer.
     */
    private suspend fun splitMessageIds(slot: String, chatId: Long, group: String, rows: List<DriveItemEntity>): Pair<Long?, List<Long>>? {
        val total = rows.maxOfOrNull { it.totalParts } ?: 0
        var head = rows.firstOrNull { it.partIndex == 0 }?.id
        val ids = LinkedHashSet<Long>()
        rows.forEach { ids += it.id }
        currentManifest.splitFileMasters[group]?.partMessageIds?.let { ids += it }
        if (head != null && total > 0 && ids.size >= total) return head to ids.toList()
        val marker = "[TD_SPLIT|ID:$group|"
        var from = 0L
        for (page in 0 until 5) {
            val req = TdApi.SearchChatMessages()
            req.chatId = chatId
            req.query = group
            req.fromMessageId = from
            req.limit = 100
            val (msgs, next) = searchResultMessages(withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) { sendForAccount(slot, req) }) ?: return null
            for (m in msgs) {
                val caption = when (val c = m.content) {
                    is TdApi.MessageDocument -> c.caption?.text
                    is TdApi.MessageVideo -> c.caption?.text
                    is TdApi.MessagePhoto -> c.caption?.text
                    is TdApi.MessageAudio -> c.caption?.text
                    else -> null
                } ?: continue
                if (m.chatId != chatId || !caption.contains(marker)) continue
                ids += m.id
                if (parseSplitMetadata(caption)?.partIndex == 0) head = m.id
            }
            if (msgs.isEmpty() || next == 0L || next == from) break
            from = next
        }
        return if (ids.isEmpty()) null else head to ids.toList()
    }

    /** Deletes the parts of a split file first and its head last, so a half-done delete stays visible. */
    private suspend fun deleteSplitMessages(slot: String, chatId: Long, head: Long?, ids: List<Long>): Boolean {
        if (ids.isEmpty()) return false
        if (head == null || head !in ids || ids.size <= 100) return deleteMessagesConfirmed(slot, chatId, ids).size == ids.size
        val parts = ids.filter { it != head }
        return deleteMessagesConfirmed(slot, chatId, parts).size == parts.size &&
            head in deleteMessagesConfirmed(slot, chatId, listOf(head))
    }

    private data class DeletedFile(
        val id: Long,
        val chatId: Long,
        val splitGroupId: String?,
        val remoteUniqueId: String = ""
    )

    /**
     * Deletes messages in chunks of 100 (up to 4 chunks in parallel) and returns the ids Telegram
     * confirmed (answer [TdApi.Ok]). A chunk with an error or no answer in time counts as not deleted.
     */
    private suspend fun deleteMessagesConfirmed(slot: String, chatId: Long, ids: List<Long>): Set<Long> {
        if (chatId == 0L || ids.isEmpty()) return emptySet()
        val chunks = ids.distinct().chunked(100)
        if (chunks.size == 1) {
            val chunk = chunks.first()
            val answer = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                sendForAccount(slot, TdApi.DeleteMessages(chatId, chunk.toLongArray(), true))
            }
            return if (answer is TdApi.Ok) chunk.toHashSet() else {
                Log.w("DriveRepo", "Delete not confirmed by Telegram: $answer")
                emptySet()
            }
        }
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val gone = HashSet<Long>(ids.size)
        val results = coroutineScope {
            chunks.map { chunk ->
                async {
                    gate.withPermit {
                        val answer = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                            sendForAccount(slot, TdApi.DeleteMessages(chatId, chunk.toLongArray(), true))
                        }
                        if (answer is TdApi.Ok) chunk else {
                            Log.w("DriveRepo", "Delete not confirmed by Telegram: $answer")
                            emptyList()
                        }
                    }
                }
            }.awaitAll()
        }
        results.forEach { gone.addAll(it) }
        return gone
    }

    /**
     * Removes files that Telegram confirmed as deleted from the manifest, marks, and Room in a
     * single manifest snapshot + atomic write (A-04), and schedules bounded off-main preview purge (A-06).
     * Uses O(delta) incremental marks and copy-on-change map updates so unrelated structures are never copied.
     */
    private suspend fun forgetDeletedFiles(
        slot: String,
        files: List<DeletedFile>,
        scheduleCloudSave: Boolean = true
    ) {
        if (files.isEmpty()) return
        val slotSavedChatId = savedMessagesChatId
        val metadataIdsToDelete = ArrayList<Long>()
        synchronized(manifestLock) {
            val cur = currentManifest
            var updatedFileMetaIds: MutableMap<String, Long>? = null
            var updatedFileMappings: MutableMap<String, String>? = null
            var updatedSplitMasters: MutableMap<String, SplitFileMaster>? = null
            val keysToRemove = ArrayList<String>(files.size)

            files.forEach { file ->
                val isSavedFile = (file.chatId == slotSavedChatId && slotSavedChatId != 0L) || file.chatId == 0L
                val idStr = file.id.toString()
                if (isSavedFile) {
                    if (cur.fileMetadataIds.containsKey(idStr)) {
                        val map = updatedFileMetaIds ?: cur.fileMetadataIds.toMutableMap().also { updatedFileMetaIds = it }
                        map.remove(idStr)?.let { metadataIdsToDelete.add(it) }
                    }
                    if (cur.fileMappings.containsKey(idStr)) {
                        val map = updatedFileMappings ?: cur.fileMappings.toMutableMap().also { updatedFileMappings = it }
                        map.remove(idStr)
                    }
                }
                file.splitGroupId?.let { gid ->
                    if (cur.splitFileMasters.containsKey(gid)) {
                        val map = updatedSplitMasters ?: cur.splitFileMasters.toMutableMap().also { updatedSplitMasters = it }
                        map.remove(gid)?.metadataMessageId?.let { metadataIdsToDelete.add(it) }
                    }
                }
                keysToRemove.add(fileMarkKey(file.chatId, file.id))
            }

            val baseItems = if (cur.stateVersion >= 2) cur.items else currentItems(cur)
            val baseTrashedFiles = if (cur.stateVersion >= 2) cur.trashedFileIds else ItemMarksLogic.trashedFiles(baseItems)
            val baseTrashedFolders = if (cur.stateVersion >= 2) cur.trashedFolderIds else ItemMarksLogic.trashedFolders(baseItems)
            val delta = ItemMarksLogic.applyIncrementalDelta(
                currentItems = baseItems,
                currentTrashedFiles = baseTrashedFiles,
                currentTrashedFolders = baseTrashedFolders,
                keys = keysToRemove
            ) { _, _ -> null }

            currentManifest = cur.copy(
                stateVersion = 2,
                fileMetadataIds = updatedFileMetaIds ?: cur.fileMetadataIds,
                fileMappings = updatedFileMappings ?: cur.fileMappings,
                splitFileMasters = updatedSplitMasters ?: cur.splitFileMasters,
                items = delta.items,
                trashedFileIds = delta.trashedFileIds,
                trashedFolderIds = delta.trashedFolderIds,
                updatedAt = maxOf(cur.updatedAt, System.currentTimeMillis() / 1000)
            )
        }
        saveLocalManifest()

        if (metadataIdsToDelete.isNotEmpty() && slotSavedChatId != 0L) {
            metadataIdsToDelete.distinct().chunked(100).forEach { chunk ->
                telegramClient.sendToSlot(slot, TdApi.DeleteMessages(slotSavedChatId, chunk.toLongArray(), true)) {}
            }
        }
        // E-01 / A-06: Bounded off-main preview cleanup so deleting thousands of files never blocks delete completion.
        val uniqueIdsToPurge = files.mapNotNull { it.remoteUniqueId.takeIf { uid -> uid.isNotBlank() } }.distinct()
        if (uniqueIdsToPurge.isNotEmpty()) {
            scheduleBoundedPreviewPurge(uniqueIdsToPurge)
        }
        val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()
        val idsByChat = files.groupBy({ it.chatId }, { it.id })
        driveDao.batchDeleteItems(idsByChat)
        if (scheduleCloudSave && accountDatabaseManager.activeSlotId.value == slot) {
            saveCloudManifest(localAlreadySaved = true)
        }
    }

    /** Purges cached preview files off-main in bounded chunks of 128 to prevent IO churn during Empty Trash. */
    private fun scheduleBoundedPreviewPurge(uniqueIds: List<String>) {
        scope.launch(Dispatchers.IO) {
            uniqueIds.chunked(128).forEach { chunk ->
                runCatching { sharpPreviewManager.get().deletePreviewsFor(chunk) }
                kotlinx.coroutines.yield()
            }
        }
    }

    /**
     * Iteratively deletes a virtual folder tree (post-order, cycle-safe, supports 500+ depth, A-05)
     * with ONE batched manifest/marks/Room update at the end instead of 2x manifest saves per folder (A-04).
     * Returns false when Telegram did not confirm every file delete: any remaining folder stays in Trash.
     */
    private suspend fun deleteVirtualFolderIterative(slot: String, rootVirtualId: String): Boolean {
        if (!cloudManifestLoaded || accountDatabaseManager.activeSlotId.value != slot) return false
        val driveDao = accountDatabaseManager.getDatabase(slot).driveDao()

        val traversal = IterativeVirtualFolderTree.collectPostOrder(rootVirtualId) { parentVid ->
            val fromDb = driveDao.getChildVirtualFolderIdsSync(parentVid)
            val fromManifest = currentManifest.virtualFolders.values
                .filter { it.parentId == parentVid }
                .map { it.id }
            (fromDb + fromManifest).distinct()
        }
        if (traversal.postOrderIds.isEmpty()) return false
        if (traversal.cycleDetected) {
            Log.w("DriveRepo", "Cycle detected while deleting virtual folder tree root=$rootVirtualId; guarded safely")
        }

        val failedVirtualIds = HashSet<String>()
        val deletedVirtualIds = ArrayList<String>(traversal.postOrderIds.size)
        val allDeletedFiles = ArrayList<DeletedFile>()
        val metadataIdsToDelete = ArrayList<Long>()
        val dbIdsByChat = HashMap<Long, MutableList<Long>>()
        val slotSavedChatId = savedMessagesChatId

        for (vid in traversal.postOrderIds) {
            if (accountDatabaseManager.activeSlotId.value != slot) return false
            val children = driveDao.getItemsByVirtualParentSync(vid)
            val childVirtualIds = children.filter { it.isFolder && it.isVirtual }.mapNotNull { it.virtualId }
            var folderAllGone = childVirtualIds.none { it in failedVirtualIds }

            val childFiles = children.filter { !it.isFolder }
            val folderDeletedFiles = ArrayList<DeletedFile>(childFiles.size)
            for ((chatId, entities) in childFiles.groupBy { it.parentChatId }) {
                if (accountDatabaseManager.activeSlotId.value != slot) return false
                val gone = deleteMessagesConfirmed(
                    slot,
                    chatId,
                    entities.filter { it.splitGroupId == null }.map { it.id }
                ).toMutableSet()
                for ((group, parts) in entities.filter { it.splitGroupId != null }.groupBy { it.splitGroupId!! }) {
                    val found = splitMessageIds(slot, chatId, group, parts) ?: continue
                    if (deleteSplitMessages(slot, chatId, found.first, found.second)) gone += found.second
                }
                for (e in entities) {
                    if (e.id in gone) {
                        e.offlinePath?.let { runCatching { File(it).delete() } }
                        folderDeletedFiles.add(DeletedFile(e.id, chatId, e.splitGroupId, e.remoteUniqueId.orEmpty()))
                    } else {
                        folderAllGone = false
                    }
                }
            }

            allDeletedFiles.addAll(folderDeletedFiles)
            if (!folderAllGone) {
                failedVirtualIds.add(vid)
                continue
            }

            deletedVirtualIds.add(vid)
            currentManifest.folderMetadataIds[vid]?.let { metadataIdsToDelete.add(it) }
            driveDao.getVirtualFolderById(vid)?.let { folderEntity ->
                dbIdsByChat.getOrPut(folderEntity.parentChatId) { ArrayList() }.add(folderEntity.id)
            }
            children.filter { !(it.isFolder && it.isVirtual) }.forEach { child ->
                dbIdsByChat.getOrPut(child.parentChatId) { ArrayList() }.add(child.id)
            }
        }

        if (accountDatabaseManager.activeSlotId.value != slot) return false

        // Single batched manifest + incremental marks + metadata cleanup + DB transaction for the entire tree (A-04).
        if (deletedVirtualIds.isNotEmpty() || allDeletedFiles.isNotEmpty()) {
            val nowSec = System.currentTimeMillis() / 1000
            synchronized(manifestLock) {
                val cur = currentManifest
                val updatedFolders = cur.virtualFolders.toMutableMap()
                val updatedMetaIds = cur.folderMetadataIds.toMutableMap()
                var updatedFileMetaIds: MutableMap<String, Long>? = null
                var updatedFileMappings: MutableMap<String, String>? = null
                var updatedSplitMasters: MutableMap<String, SplitFileMaster>? = null
                val updatedDeletedIds = cur.deletedFolderIds.toMutableMap()
                val keysToRemove = ArrayList<String>(deletedVirtualIds.size + allDeletedFiles.size)

                for (vid in deletedVirtualIds) {
                    updatedFolders.remove(vid)
                    updatedMetaIds.remove(vid)?.let { metadataIdsToDelete.add(it) }
                    updatedDeletedIds[vid] = nowSec
                    keysToRemove.add(ItemMarksLogic.vfKey(vid))
                }
                for (df in allDeletedFiles) {
                    val isSaved = (df.chatId == slotSavedChatId && slotSavedChatId != 0L) || df.chatId == 0L
                    val idStr = df.id.toString()
                    if (isSaved) {
                        if (cur.fileMetadataIds.containsKey(idStr)) {
                            val map = updatedFileMetaIds ?: cur.fileMetadataIds.toMutableMap().also { updatedFileMetaIds = it }
                            map.remove(idStr)?.let { metadataIdsToDelete.add(it) }
                        }
                        if (cur.fileMappings.containsKey(idStr)) {
                            val map = updatedFileMappings ?: cur.fileMappings.toMutableMap().also { updatedFileMappings = it }
                            map.remove(idStr)
                        }
                    }
                    df.splitGroupId?.let { gid ->
                        if (cur.splitFileMasters.containsKey(gid)) {
                            val map = updatedSplitMasters ?: cur.splitFileMasters.toMutableMap().also { updatedSplitMasters = it }
                            map.remove(gid)?.metadataMessageId?.let { metadataIdsToDelete.add(it) }
                        }
                    }
                    keysToRemove.add(fileMarkKey(df.chatId, df.id))
                    dbIdsByChat.getOrPut(df.chatId) { ArrayList() }.add(df.id)
                }

                val baseItems = if (cur.stateVersion >= 2) cur.items else currentItems(cur)
                val baseTrashedFiles = if (cur.stateVersion >= 2) cur.trashedFileIds else ItemMarksLogic.trashedFiles(baseItems)
                val baseTrashedFolders = if (cur.stateVersion >= 2) cur.trashedFolderIds else ItemMarksLogic.trashedFolders(baseItems)
                val delta = ItemMarksLogic.applyIncrementalDelta(
                    currentItems = baseItems,
                    currentTrashedFiles = baseTrashedFiles,
                    currentTrashedFolders = baseTrashedFolders,
                    keys = keysToRemove
                ) { _, _ -> null }

                currentManifest = cur.copy(
                    stateVersion = 2,
                    virtualFolders = updatedFolders,
                    folderMetadataIds = updatedMetaIds,
                    fileMetadataIds = updatedFileMetaIds ?: cur.fileMetadataIds,
                    fileMappings = updatedFileMappings ?: cur.fileMappings,
                    splitFileMasters = updatedSplitMasters ?: cur.splitFileMasters,
                    deletedFolderIds = updatedDeletedIds,
                    items = delta.items,
                    trashedFileIds = delta.trashedFileIds,
                    trashedFolderIds = delta.trashedFolderIds,
                    updatedAt = maxOf(cur.updatedAt, nowSec)
                )
            }
            saveLocalManifest()

            if (metadataIdsToDelete.isNotEmpty() && slotSavedChatId != 0L) {
                metadataIdsToDelete.distinct().chunked(100).forEach { chunk ->
                    telegramClient.sendToSlot(slot, TdApi.DeleteMessages(slotSavedChatId, chunk.toLongArray(), true)) {}
                }
            }
            val uniqueIdsToPurge = allDeletedFiles.mapNotNull { it.remoteUniqueId.takeIf { uid -> uid.isNotBlank() } }.distinct()
            if (uniqueIdsToPurge.isNotEmpty()) {
                scheduleBoundedPreviewPurge(uniqueIdsToPurge)
            }
            if (dbIdsByChat.isNotEmpty()) {
                driveDao.batchDeleteItems(dbIdsByChat)
            }
        }

        return failedVirtualIds.isEmpty()
    }

    fun downloadFolderContents(folder: DriveItem.Folder) {
        if (folder.isVirtual) {
            folder.virtualId?.let { downloadVirtualFolderRecursive(it, folder.name) }
        } else {
            val slot = accountDatabaseManager.activeSlotId.value
            scope.launch {
                val prepOpId = "dl_prep_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}"
                transferRepository.operationProgressStore.startPreparing(
                    opId = prepOpId,
                    slot = slot,
                    kind = OperationKind.DOWNLOAD,
                    destLabel = folder.name
                )
                val collected = ArrayList<DriveItem.File>()
                try {
                    var cursor = 0L
                    while (accountDatabaseManager.activeSlotId.value == slot) {
                        val page = sendForAccount(slot, TdApi.GetChatHistory(folder.telegramChatId, cursor, 0, 100, false))
                        if (page !is TdApi.Messages) break
                        val messages = page.messages.filter { it.id != cursor }
                        if (messages.isEmpty()) break
                        for (message in messages) {
                            if (message.sendingState != null) continue
                            val item = mapMessageToEntity(folder.telegramChatId, message) ?: continue
                            if (accountDatabaseManager.activeSlotId.value != slot) return@launch
                            // A big file in parts is saved once (from its first part, joined); never once per part.
                            if (!item.isFolder && item.partIndex == 0) {
                                collected.add(
                                    DriveItem.File(
                                        id = message.id,
                                        name = item.name,
                                        mimeType = item.mimeType ?: "application/octet-stream",
                                        size = item.size,
                                        telegramFileId = item.telegramFileId,
                                        parentChatId = folder.telegramChatId,
                                        remoteUniqueId = item.remoteUniqueId ?: "",
                                        splitGroupId = item.splitGroupId,
                                        totalParts = item.totalParts,
                                        virtualParentId = item.virtualParentId,
                                        isEncrypted = item.isEncrypted,
                                        createdAt = item.createdAt
                                    )
                                )
                            }
                        }
                        transferRepository.operationProgressStore.updatePreparingCount(prepOpId, collected.size)
                        cursor = messages.last().id
                    }
                    if (collected.isNotEmpty() && accountDatabaseManager.activeSlotId.value == slot) {
                        downloadFiles(collected)
                    }
                } finally {
                    transferRepository.operationProgressStore.removeImmediately(prepOpId)
                }
            }
        }
    }

    private fun downloadVirtualFolderRecursive(virtualId: String, folderName: String = "") {
        val slot = accountDatabaseManager.activeSlotId.value
        scope.launch {
            val prepOpId = "dl_prep_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}"
            transferRepository.operationProgressStore.startPreparing(
                opId = prepOpId,
                slot = slot,
                kind = OperationKind.DOWNLOAD,
                destLabel = folderName
            )
            val collected = ArrayList<DriveItem.File>()
            try {
                val visited = HashSet<String>()
                val queue = ArrayDeque<String>()
                queue.add(virtualId)
                while (queue.isNotEmpty()) {
                    val currentVf = queue.removeFirst()
                    if (!visited.add(currentVf)) continue
                    val children = driveDao.getItemsByVirtualParentSync(currentVf)
                    for (child in children) {
                        if (child.isFolder && child.isVirtual) {
                            child.virtualId?.let { queue.add(it) }
                        } else if (!child.isFolder && child.partIndex == 0) {
                            collected.add(
                                DriveItem.File(
                                    id = child.id,
                                    name = child.name,
                                    mimeType = child.mimeType ?: "application/octet-stream",
                                    size = child.size,
                                    telegramFileId = child.telegramFileId,
                                    parentChatId = child.parentChatId,
                                    remoteUniqueId = child.remoteUniqueId ?: "",
                                    splitGroupId = child.splitGroupId,
                                    totalParts = child.totalParts,
                                    virtualParentId = child.virtualParentId,
                                    isEncrypted = child.isEncrypted,
                                    createdAt = child.createdAt
                                )
                            )
                        }
                    }
                    transferRepository.operationProgressStore.updatePreparingCount(prepOpId, collected.size)
                }
                if (collected.isNotEmpty()) {
                    downloadFiles(collected)
                }
            } finally {
                transferRepository.operationProgressStore.removeImmediately(prepOpId)
            }
        }
    }

    private suspend fun sendForAccount(slot: String, request: TdApi.Function<out TdApi.Object>): TdApi.Object? =
        suspendCancellableCoroutine { continuation ->
            val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
            telegramClient.sendToSlot(slot, request) { result ->
                if (resumed.compareAndSet(false, true) && continuation.isActive) {
                    runCatching { continuation.resume(result) }
                }
            }
        }

    private suspend fun sendTdSuspend(function: TdApi.Function<*>): TdApi.Object? {
        return suspendCancellableCoroutine { cont ->
            val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
            telegramClient.send(function) { result ->
                if (resumed.compareAndSet(false, true) && cont.isActive) {
                    runCatching { cont.resume(result) }
                }
            }
        }
    }

    private fun buildTargetCaption(
        existingCaption: String,
        fileName: String,
        targetVirtualFolderId: String,
        isEncrypted: Boolean,
        originalTimestamp: Long = 0L
    ): String = SplitCaption.buildTargetCaption(
        existingCaption = existingCaption,
        fileName = fileName,
        targetVirtualFolderId = targetVirtualFolderId,
        isEncrypted = isEncrypted,
        originalTimestamp = originalTimestamp
    )

    fun cancelMoveCopyJob(jobId: String) {
        cancelledMoveCopyJobIds.add(jobId)
        val existingOp = transferRepository.backgroundOps.value[jobId]
        val running = synchronized(moveCopyLaunchLock) {
            activeMoveCopySlots.remove(jobId)
            activeMoveCopyJobs.remove(jobId)
        }
        running?.cancel()
        if (existingOp != null && existingOp.phase != OperationPhase.PREPARING) {
            val doneCount = existingOp.completed.coerceIn(0, existingOp.total)
            val skippedCount = existingOp.skippedCount.coerceAtLeast(0)
            val cancelledRemaining = (existingOp.total - doneCount - skippedCount).coerceAtLeast(0)
            val doneBytes = existingOp.completedBytes.coerceIn(0L, existingOp.totalBytes)
            // Beta.6 rule: Copy/Move percentage strictly by completed FILE COUNT (capped at 99% on cancel).
            val pct = if (existingOp.total > 0) {
                OperationProgressStore.floorCountPercent(doneCount, existingOp.total).coerceIn(0, 99)
            } else {
                0
            }
            val frac = if (existingOp.total > 0) {
                (doneCount.toFloat() / existingOp.total.toFloat()).coerceIn(0f, 0.99f)
            } else {
                0f
            }
            transferRepository.finishBackgroundOpWithShortDisplay(
                existingOp.copy(
                    completed = doneCount,
                    cancelledCount = cancelledRemaining,
                    completedBytes = doneBytes,
                    percentageOverride = pct,
                    progressFractionOverride = frac,
                    isIndeterminate = false,
                    waitingForNetwork = false,
                    waitingFloodSec = 0,
                    waitingCoolDownSec = 0,
                    waitingTelegramPacing = false,
                    phase = OperationPhase.CANCELLED
                )
            )
        } else {
            transferRepository.removeBackgroundOp(jobId)
        }
        scope.launch {
            runCatching { running?.join() }
            val latest = runCatching { moveCopyJobStore.load(jobId) }.getOrNull()
            runCatching { moveCopyJobStore.delete(jobId) }
            moveCopyJobMutexes.remove(jobId)
            val callback = moveCopyCallbacks.remove(jobId)
            if (callback != null) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    callback(latest?.doneCount ?: 0)
                }
            }
        }
    }

    /**
     * Stops and awaits all running Move/Copy jobs belonging to [slot], clears their progress
     * indicators, and deletes their journals. Called before deleting slot storage on logout.
     */
    suspend fun stopAndDeleteMoveCopyJobsForSlot(slot: String) {
        val clean = slot.ifBlank { "default" }
        val toStop = synchronized(moveCopyLaunchLock) {
            val matchingIds = activeMoveCopySlots.entries
                .filter { it.value == clean }
                .map { it.key }
            matchingIds.mapNotNull { id ->
                cancelledMoveCopyJobIds.add(id)
                activeMoveCopySlots.remove(id)
                transferRepository.removeBackgroundOp(id)
                moveCopyCallbacks.remove(id)
                activeMoveCopyJobs.remove(id)?.also { it.cancel() }
            }
        }
        toStop.forEach { runCatching { it.join() } }
        runCatching { moveCopyJobStore.deleteForSlot(clean) }
        runCatching { telegramSendGate.resetSlotForLogout(clean) }
        runCatching { folderStatsCacheStore.deleteForSlot(clean) }
        if (activeSlot() == clean) {
            folderStatsCachePersistJob?.cancel()
            folderStatsCachePersistJob = null
            latestLiveFolderStats = null
            latestFolderStatsIndex = null
            cachedFolderStatsLookup = null
        }
    }

    fun clearSplitNotices() { skippedSplits.value = emptyList() }

    fun clearChannelDeleteOffer() { _channelDeleteOffer.value = null }

    fun confirmDeleteMovedSourceChannel(channelChatId: Long) {
        val offer = _channelDeleteOffer.value
        _channelDeleteOffer.value = null
        val slot = activeSlot()
        scope.launch(Dispatchers.IO) {
            if (!cloudManifestLoaded) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.sync_verifying_wait), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val folder = DriveItem.Folder(
                id = channelChatId,
                parentChatId = savedMessagesChatId,
                name = offer?.channelName ?: "Channel",
                telegramChatId = channelChatId,
                isStarred = false,
                isVirtual = false
            )
            permanentlyDeleteItems(listOf(folder), slot)
        }
    }

    private fun showPaused(job: MoveCopyJob) {
        if (activeSlot() == job.slot) pausedJobs.update { list -> list.filterNot { it.jobId == job.jobId } + job }
    }

    fun dismissPausedJobNotice(jobId: String) {
        pausedJobs.update { list -> list.filterNot { it.jobId == jobId } }
    }

    fun decidePausedJob(jobId: String, resume: Boolean) {
        scope.launch {
            val job = moveCopyJobStore.load(jobId) ?: run {
                pausedJobs.update { list -> list.filterNot { it.jobId == jobId } }
                return@launch
            }
            if (job.slot != activeSlot() || activeMoveCopyJobs.containsKey(jobId)) return@launch
            if (resume) {
                val activeWait = telegramSendGate.activeWaitStatus(job.slot)
                if (activeWait != null && !activeWait.isCoolDown && activeWait.remainingSec > 0 && !job.isSameChatMove) {
                    val waitLabel = TelegramSendGate.formatWaitCountdown(activeWait.remainingSec)
                    val refreshed = job.copy(
                        floodUntilMs = maxOf(job.floodUntilMs, activeWait.untilEpochMs),
                        pauseReason = "Telegram rate limit active · wait $waitLabel before resuming."
                    )
                    runCatching { moveCopyJobStore.save(refreshed) }
                    showPaused(refreshed)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            "Telegram rate limit active — wait $waitLabel before resuming.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
                when (val decision = MoveCopyQueuePlanner.evaluateManualResume(job.copy(floodUntilMs = 0L))) {
                    is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch -> {
                        moveCopyJobStore.save(decision.updatedJob)
                        pausedJobs.update { list -> list.filterNot { it.jobId == jobId } }
                        launchMoveCopyJob(decision.updatedJob)
                    }
                    is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop -> {
                        moveCopyJobStore.save(decision.updatedJob)
                        showPaused(decision.updatedJob)
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                decision.updatedJob.pauseReason.ifBlank { context.getString(R.string.bg_op_stopped_crash_loop) },
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            } else {
                cancelMoveCopyJob(jobId)
                pausedJobs.update { list -> list.filterNot { it.jobId == jobId } }
            }
        }
    }

    fun resumeMoveCopyJobs() {
        val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        scope.launch {
            try {
                val ready = withTimeoutOrNull(15_000L) {
                    sendTdSuspend(TdApi.GetAuthorizationState())
                } is TdApi.AuthorizationStateReady
                if (!ready) return@launch
                val pendingJobs = runCatching { moveCopyJobStore.loadForSlot(slot) }.getOrDefault(emptyList())
                val persistedGateWait = telegramSendGate.activeWaitStatus(slot)
                for (job in pendingJobs) {
                    if (job.jobId in cancelledMoveCopyJobIds) {
                        runCatching { moveCopyJobStore.delete(job.jobId) }
                        continue
                    }
                    if (job.isComplete) {
                        runCatching { moveCopyJobStore.delete(job.jobId) }
                        continue
                    }
                    val alreadyRunning = synchronized(moveCopyLaunchLock) {
                        activeMoveCopyJobs[job.jobId]?.isActive == true
                    }
                    if (alreadyRunning) continue
                    // Q2=A: If a persisted >30m flood wait is still active after restart, keep job cleanly
                    // paused with honest countdown instead of hammering Telegram on launch.
                    val effectiveFloodUntil = maxOf(
                        job.floodUntilMs,
                        if (persistedGateWait != null && !persistedGateWait.isCoolDown) persistedGateWait.untilEpochMs else 0L
                    )
                    val remFloodSec = ((effectiveFloodUntil - System.currentTimeMillis() + 999L) / 1000L).toInt().coerceAtLeast(0)
                    if (!job.isSameChatMove && remFloodSec > TelegramSendGate.AUTO_RESUME_MAX_WAIT_SEC) {
                        val paused = job.copy(
                            status = MoveCopyJobStatus.PAUSED_ERROR,
                            floodUntilMs = effectiveFloodUntil,
                            pauseReason = "Paused to protect your account · Telegram wait ${TelegramSendGate.formatWaitCountdown(remFloodSec)}."
                        )
                        runCatching { moveCopyJobStore.save(paused) }
                        showPaused(paused)
                        continue
                    }
                    when (val decision = MoveCopyQueuePlanner.evaluateResumeLaunch(job)) {
                        is MoveCopyQueuePlanner.ResumeLaunchDecision.AbortCrashLoop -> {
                            runCatching { moveCopyJobStore.save(decision.updatedJob) }
                            showPaused(decision.updatedJob)
                            if (!job.pausedDueToCrash && job.floodUntilMs <= 0L) {
                                kotlinx.coroutines.withContext(Dispatchers.Main) {
                                    Toast.makeText(context, R.string.bg_op_stopped_crash_loop, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        is MoveCopyQueuePlanner.ResumeLaunchDecision.Launch -> {
                            runCatching { moveCopyJobStore.save(decision.updatedJob) }
                            launchMoveCopyJob(decision.updatedJob)
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e("DriveRepo", "resumeMoveCopyJobs failed: ${t.message}", t)
            }
        }
    }

    /**
     * Creates a virtual folder synchronously inside a Copy/Move folder-tree mirror operation and
     * returns its new virtualId.
     */
    private suspend fun createVirtualFolderSync(
        slot: String,
        name: String,
        parentId: String
    ): String {
        val id = "vf_${System.nanoTime()}"
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000
        val folder = VirtualFolder(id, name.trim().ifBlank { "Folder" }, parentId, nowSec, "virtual_folder", false, updatedAt = nowSec)
        val entity = synchronized(manifestLock) {
            val updatedFolders = currentManifest.virtualFolders.toMutableMap()
            updatedFolders[id] = folder
            currentManifest = currentManifest.copy(virtualFolders = updatedFolders, updatedAt = nowSec)
            saveLocalManifest()
            buildVirtualFolderEntity(folder)
        }
        accountDatabaseManager.getDatabase(slot).driveDao().insertItems(listOf(entity))
        return id
    }

    /**
     * Streams every movable message from a Telegram channel folder page-by-page without any fixed
     * page cap (so huge channels with 2,000+ files are never truncated) and maps them into
     * [MoveCopyJobItem]s while preserving renames, stars, `[VF:]`, and split-group metadata.
     */
    private suspend fun streamChannelFolderItemsForJob(
        slot: String,
        channelChatId: Long,
        targetDestVirtualId: String,
        onPageScanned: (Int) -> Unit = {}
    ): Pair<List<MoveCopyJobItem>, Int> {
        val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()
        val localRowsById = slotDao.getFilesByChatSync(channelChatId).associateBy { it.id }
        val result = ArrayList<MoveCopyJobItem>()
        val seenMsgIds = HashSet<Long>()
        val seenSplitGroups = HashSet<String>()
        var fromMessageId = 0L
        var safetyPages = 0
        while (safetyPages < 2_000) {
            if (activeSlot() != slot) break
            val answer = withTimeoutOrNull(30_000L) {
                sendForAccount(slot, TdApi.GetChatHistory(channelChatId, fromMessageId, 0, 100, false))
            } as? TdApi.Messages ?: break
            val batch = answer.messages.filterNotNull()
            if (batch.isEmpty()) break
            for (m in batch) {
                if (!seenMsgIds.add(m.id)) continue
                if (!isMovableFolderContent(m.content) || m.sendingState != null) continue
                val entity = localRowsById[m.id] ?: mapMessageToEntity(channelChatId, m) ?: continue
                if (entity.isFolder || entity.isTrashed) continue
                if (entity.splitGroupId != null) {
                    if (!seenSplitGroups.add(entity.splitGroupId)) continue
                }
                // Cache already-fetched TDLib messages so processCrossChatPipeline skips redundant GetMessages RPCs (S5).
                channelScanPrefetchCache[channelChatId to m.id] = m
                result.add(
                    MoveCopyJobItem(
                        sourceChatId = channelChatId,
                        sourceMessageId = entity.id,
                        sourceVirtualId = entity.virtualParentId ?: "0",
                        fileName = entity.name,
                        size = entity.size,
                        mimeType = entity.mimeType,
                        isEncrypted = entity.isEncrypted,
                        originalTimestamp = entity.createdAt,
                        thumbnailPath = entity.thumbnailPath,
                        localPath = entity.localPath,
                        remoteUniqueId = entity.remoteUniqueId.orEmpty(),
                        state = MoveCopyItemState.PENDING,
                        isSplit = entity.splitGroupId != null || entity.totalParts > 1,
                        isStarred = entity.isStarred,
                        mediaAlbumId = m.mediaAlbumId,
                        splitGroupId = entity.splitGroupId,
                        totalParts = entity.totalParts.coerceAtLeast(1),
                        destVirtualId = targetDestVirtualId
                    )
                )
            }
            onPageScanned(result.size)
            val oldest = batch.minOf { it.id }
            if (oldest == fromMessageId) break
            fromMessageId = oldest
            safetyPages++
        }
        val truncatedCount = if (safetyPages >= 2_000) {
            CrashLog.record("move_channel_scan_truncated pages=$safetyPages count=${result.size}")
            1
        } else 0
        // Oldest first so destination order mirrors original order.
        result.sortBy { it.sourceMessageId }
        return result to truncatedCount
    }

    /**
     * Unified Google Drive-style Copy/Move entry point for files AND folders across ALL sector
     * combinations (Saved root, virtual folders, channel folders, nested folder trees).
     */
    fun moveOrCopyItems(
        itemsToProcess: List<DriveItem>,
        destination: MoveCopyDestination,
        isCopy: Boolean,
        onComplete: (Int) -> Unit = {}
    ) {
        scope.launch {
            val jobId = "mc_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
            var preparingBannerShown = false
            try {
                val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                val slotSavedChatId = savedMessagesChatId
                val slotDao = accountDatabaseManager.getDatabase(slot).driveDao()

                val destChatId = when {
                    destination.isRoot -> slotSavedChatId
                    destination.isVirtual -> {
                        val resolved = resolveTargetChatForVirtualParent(destination.targetVirtualId)
                        if (resolved != 0L) resolved
                        else if (destination.targetChatId != 0L) destination.targetChatId
                        else slotSavedChatId
                    }
                    else -> if (destination.targetChatId == 0L) slotSavedChatId else destination.targetChatId
                }
                val destVirtualId = when {
                    destination.isRoot -> "0"
                    destination.isVirtual -> destination.targetVirtualId.ifBlank { "0" }
                    else -> "0"
                }
                if (destChatId == 0L) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Destination chat is not ready yet. Please wait for Telegram to connect.", Toast.LENGTH_LONG).show()
                        onComplete(0)
                    }
                    return@launch
                }

                val destIsSaved = destChatId == slotSavedChatId && slotSavedChatId != 0L
                val selectedFiles = itemsToProcess.filterIsInstance<DriveItem.File>()
                val selectedFolders = itemsToProcess.filterIsInstance<DriveItem.Folder>()
                val opKind = if (isCopy) TransferRepository.BackgroundOpKind.COPY else TransferRepository.BackgroundOpKind.MOVE
                val opStartedAt = System.currentTimeMillis()

                fun emitPreparing(scanned: Int) {
                    preparingBannerShown = true
                    transferRepository.updateBackgroundOp(
                        TransferRepository.BackgroundOpProgress(
                            opId = jobId,
                            slot = slot,
                            kind = opKind,
                            destLabel = destination.label,
                            completed = 0,
                            total = 0,
                            startedAtMs = opStartedAt,
                            isIndeterminate = true,
                            phase = OperationPhase.PREPARING,
                            preparingScannedCount = scanned
                        )
                    )
                }

                val jobItems = ArrayList<MoveCopyJobItem>(selectedFiles.size)
                val seen = HashSet<Pair<Long, Long>>()
                var reparentedVirtualFolders = 0
                val blockedCycleNames = ArrayList<String>()
                var sourceChannelForDeleteOffer: Pair<Long, String>? = null
                var diagDedupSkips = 0
                var diagSameFolderSkips = 0
                var diagTruncs = 0

                // 1. Direct file items
                for (file in selectedFiles) {
                    val fromChatId = if (file.parentChatId == 0L) slotSavedChatId else file.parentChatId
                    if (!seen.add(fromChatId to file.id)) {
                        diagDedupSkips++
                        continue
                    }
                    val fromVirtualId = file.virtualParentId ?: "0"
                    if (!isCopy && fromChatId == destChatId && fromVirtualId == destVirtualId) {
                        diagSameFolderSkips++
                        continue
                    }
                    jobItems.add(
                        MoveCopyJobItem(
                            sourceChatId = fromChatId,
                            sourceMessageId = file.id,
                            sourceVirtualId = fromVirtualId,
                            fileName = file.name,
                            size = file.size,
                            mimeType = file.mimeType,
                            isEncrypted = file.isEncrypted,
                            originalTimestamp = file.createdAt,
                            thumbnailPath = file.thumbnailPath,
                            localPath = file.localPath,
                            remoteUniqueId = file.remoteUniqueId,
                            state = MoveCopyItemState.PENDING,
                            isSplit = file.splitGroupId != null || file.totalParts > 1,
                            isStarred = file.isStarred,
                            splitGroupId = file.splitGroupId,
                            totalParts = file.totalParts.coerceAtLeast(1),
                            destVirtualId = destVirtualId
                        )
                    )
                }

                // 2. Folder items (Virtual folders AND Channel folders) routed through the same unified engine
                if (selectedFolders.isNotEmpty()) {
                    emitPreparing(jobItems.size)
                    val allDbFolders = slotDao.getAllFoldersIncludingTrashedSync()
                    val activeVirtualFolders = synchronized(manifestLock) { currentManifest.virtualFolders.toMap() }

                    for (folder in selectedFolders) {
                        if (folder.isCreating) continue
                        if (folder.isVirtual && !folder.virtualId.isNullOrBlank()) {
                            val srcVfId = folder.virtualId
                            val srcChat = resolveTargetChatForVirtualParent(srcVfId).takeIf { it != 0L } ?: slotSavedChatId
                            val srcParentVf = activeVirtualFolders[srcVfId]?.parentId ?: folder.virtualParentId ?: "0"

                            if (!isCopy && srcChat == destChatId) {
                                // Same-chat Virtual Folder MOVE: re-parent atomically with cycle protection!
                                if (srcParentVf == destVirtualId) continue
                                if (MoveCopyEngine.hasVirtualFolderCycle(srcVfId, destVirtualId, activeVirtualFolders)) {
                                    blockedCycleNames.add(folder.name)
                                    continue
                                }
                                val nowSec = System.currentTimeMillis() / 1000
                                synchronized(manifestLock) {
                                    val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                                    val cur = updatedFolders[srcVfId]
                                    if (cur != null) {
                                        updatedFolders[srcVfId] = cur.copy(parentId = destVirtualId, updatedAt = nowSec)
                                        currentManifest = currentManifest.copy(virtualFolders = updatedFolders, updatedAt = nowSec)
                                        saveLocalManifest()
                                    }
                                }
                                slotDao.updateVirtualFolderParent(srcVfId, destVirtualId)
                                reparentedVirtualFolders++
                            } else {
                                // Virtual Folder COPY (any dest) OR Virtual Folder MOVE to another chat (channel):
                                // Recursively mirror nested virtual folder structure & enqueue all files!
                                val descendants = collectDescendantVirtualIds(srcVfId, allDbFolders)
                                val vfMap = HashMap<String, String>()
                                if (destIsSaved) {
                                    // Create mirrored virtual folder hierarchy in destination
                                    val orderedByDepth = descendants.sortedBy { vid ->
                                        var d = 0
                                        var c = vid
                                        val vis = HashSet<String>()
                                        while (c != srcVfId && c.startsWith("vf_") && vis.add(c) && d < 100) {
                                            c = activeVirtualFolders[c]?.parentId ?: break
                                            d++
                                        }
                                        d
                                    }
                                    for (vid in orderedByDepth) {
                                        val orig = activeVirtualFolders[vid]
                                        val origName = orig?.name ?: allDbFolders.firstOrNull { it.virtualId == vid }?.name ?: folder.name
                                        val mappedParent = if (vid == srcVfId) destVirtualId else (vfMap[orig?.parentId] ?: destVirtualId)
                                        vfMap[vid] = createVirtualFolderSync(slot, origName, mappedParent)
                                    }
                                }
                                val childFiles = descendants.chunked(500).flatMap { chunk ->
                                    slotDao.getFilesByVirtualParentsSync(chunk)
                                }.filter { !it.isTrashed && it.partIndex == 0 }
                                for (entity in childFiles) {
                                    val fromChatId = if (entity.parentChatId == 0L) slotSavedChatId else entity.parentChatId
                                    if (!seen.add(fromChatId to entity.id)) continue
                                    val targetVf = if (destIsSaved) (vfMap[entity.virtualParentId] ?: destVirtualId) else "0"
                                    jobItems.add(
                                        MoveCopyJobItem(
                                            sourceChatId = fromChatId,
                                            sourceMessageId = entity.id,
                                            sourceVirtualId = entity.virtualParentId ?: "0",
                                            fileName = entity.name,
                                            size = entity.size,
                                            mimeType = entity.mimeType,
                                            isEncrypted = entity.isEncrypted,
                                            originalTimestamp = entity.createdAt,
                                            thumbnailPath = entity.thumbnailPath,
                                            localPath = entity.localPath,
                                            remoteUniqueId = entity.remoteUniqueId.orEmpty(),
                                            state = MoveCopyItemState.PENDING,
                                            isSplit = entity.splitGroupId != null || entity.totalParts > 1,
                                            isStarred = entity.isStarred,
                                            splitGroupId = entity.splitGroupId,
                                            totalParts = entity.totalParts.coerceAtLeast(1),
                                            destVirtualId = targetVf
                                        )
                                    )
                                }
                                emitPreparing(jobItems.size)
                            }
                        } else if (folder.telegramChatId != 0L && folder.telegramChatId != destChatId) {
                            // Channel folder MOVE or COPY -> Saved root, Virtual folder, or another Channel!
                            // Preserves destination.targetVirtualId (never drops it!) and NEVER auto-calls DeleteChat.
                            val targetVfForChannel = if (destIsSaved) {
                                // Create a matching virtual folder inside the target if moving/copying a channel into Saved/Virtual
                                if (destVirtualId == "0") createVirtualFolderSync(slot, folder.name, "0")
                                else createVirtualFolderSync(slot, folder.name, destVirtualId)
                            } else {
                                "0"
                            }
                            val baseCount = jobItems.size
                            val (channelItems, truncs) = streamChannelFolderItemsForJob(
                                slot = slot,
                                channelChatId = folder.telegramChatId,
                                targetDestVirtualId = targetVfForChannel,
                                onPageScanned = { scanned -> emitPreparing(baseCount + scanned) }
                            )
                            diagTruncs += truncs
                            for (ci in channelItems) {
                                if (seen.add(ci.sourceChatId to ci.sourceMessageId)) {
                                    jobItems.add(ci)
                                }
                            }
                            if (!isCopy && selectedFolders.size == 1 && selectedFiles.isEmpty()) {
                                sourceChannelForDeleteOffer = folder.telegramChatId to folder.name
                            }
                        }
                    }
                }

                if (reparentedVirtualFolders > 0) {
                    saveCloudManifest()
                }

                if (blockedCycleNames.isNotEmpty()) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            "Cannot move folder into itself or a subfolder: ${blockedCycleNames.joinToString()}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                if (jobItems.isEmpty()) {
                    if (preparingBannerShown) transferRepository.removeBackgroundOp(jobId)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onComplete(reparentedVirtualFolders)
                    }
                    return@launch
                }

                val job = MoveCopyJob(
                    jobId = jobId,
                    slot = slot,
                    isCopy = isCopy,
                    destChatId = destChatId,
                    destVirtualId = destVirtualId,
                    destLabel = destination.label,
                    createdAt = opStartedAt,
                    sameChatBatchedLocally = false,
                    items = jobItems,
                    resumeLaunchCount = 1,
                    totalResumeCount = 0,
                    lastLaunchProgressCount = 0,
                    status = MoveCopyJobStatus.RUNNING,
                    sourceChannelToOfferDelete = sourceChannelForDeleteOffer?.first,
                    sourceChannelName = sourceChannelForDeleteOffer?.second
                )
                moveCopyJobStore.save(job)
                moveCopyDiagInitStats[jobId] = Triple(diagDedupSkips, diagSameFolderSkips, diagTruncs)
                moveCopyCallbacks[jobId] = { count -> onComplete(count + reparentedVirtualFolders) }
                launchMoveCopyJob(job)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (preparingBannerShown) transferRepository.removeBackgroundOp(jobId)
                throw ce
            } catch (t: Throwable) {
                if (preparingBannerShown) transferRepository.removeBackgroundOp(jobId)
                Log.e("DriveRepo", "moveOrCopyItems failed: ${t.message}", t)
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    Toast.makeText(context, context.getString(R.string.move_not_confirmed, itemsToProcess.size), Toast.LENGTH_LONG).show()
                    onComplete(0)
                }
            }
        }
    }

    private fun launchMoveCopyJob(initialJob: MoveCopyJob) {
        val jobId = initialJob.jobId
        val slot = initialJob.slot.ifBlank { "default" }
        var myJob: kotlinx.coroutines.Job? = null
        val jobToStart: kotlinx.coroutines.Job = synchronized(moveCopyLaunchLock) {
            val existing = activeMoveCopyJobs[jobId]
            if (existing != null && existing.isActive) return
            cancelledMoveCopyJobIds.remove(jobId)
            val created = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    runMoveCopyJob(jobId)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e("DriveRepo", "Move/Copy job $jobId stopped unexpectedly: ${t.message}", t)
                    CrashLog.record("move paused ${t.javaClass.simpleName}")
                    if (slot == activeSlot() && jobId !in cancelledMoveCopyJobIds) {
                        val reason = t.message?.takeIf { it.isNotBlank() }?.take(120) ?: t.javaClass.simpleName
                        val paused = moveCopyJobStore.load(jobId)?.copy(
                            pausedDueToCrash = true,
                            status = MoveCopyJobStatus.PAUSED_ERROR,
                            pauseReason = "Paused: $reason"
                        )
                        if (paused != null) {
                            runCatching { moveCopyJobStore.save(paused) }
                                .onSuccess { showPaused(paused) }
                                .onFailure {
                                    scope.launch(Dispatchers.Main) {
                                        Toast.makeText(context, "Move/Copy stopped. Could not save progress.", Toast.LENGTH_LONG).show()
                                    }
                                }
                        }
                    }
                } finally {
                    val removed = synchronized(moveCopyLaunchLock) {
                        val self = myJob
                        val wasRemoved = self != null && activeMoveCopyJobs.remove(jobId, self)
                        if (wasRemoved) activeMoveCopySlots.remove(jobId)
                        wasRemoved
                    }
                    if (removed && transferRepository.backgroundOps.value[jobId]?.isTerminal != true) {
                        transferRepository.removeBackgroundOp(jobId)
                    }
                }
            }
            myJob = created
            activeMoveCopyJobs[jobId] = created
            activeMoveCopySlots[jobId] = slot
            created
        }
        jobToStart.start()
    }

    private fun extractTdCaption(msg: TdApi.Message?): String = when (val c = msg?.content) {
        is TdApi.MessageDocument -> c.caption?.text.orEmpty()
        is TdApi.MessagePhoto -> c.caption?.text.orEmpty()
        is TdApi.MessageVideo -> c.caption?.text.orEmpty()
        is TdApi.MessageAudio -> c.caption?.text.orEmpty()
        is TdApi.MessageAnimation -> c.caption?.text.orEmpty()
        else -> ""
    }

    private fun extractTdRemoteUniqueId(msg: TdApi.Message?): String? = when (val c = msg?.content) {
        is TdApi.MessageDocument -> c.document?.document?.remote?.uniqueId
        is TdApi.MessageVideo -> c.video?.video?.remote?.uniqueId
        is TdApi.MessagePhoto -> c.photo?.sizes?.lastOrNull { it != null }?.photo?.remote?.uniqueId
        is TdApi.MessageAudio -> c.audio?.audio?.remote?.uniqueId
        is TdApi.MessageAnimation -> c.animation?.animation?.remote?.uniqueId
        else -> null
    }

    private fun toCrossChatInputFile(tdFile: TdApi.File?): TdApi.InputFile? {
        if (tdFile == null) return null
        if (tdFile.id != 0) return TdApi.InputFileId(tdFile.id)
        val remoteId = tdFile.remote?.id
        return if (!remoteId.isNullOrEmpty()) TdApi.InputFileRemote(remoteId) else null
    }

    private fun buildCrossChatInputContent(
        content: TdApi.MessageContent?,
        formattedCaption: TdApi.FormattedText
    ): TdApi.InputMessageContent? = when (content) {
        is TdApi.MessageDocument -> {
            val inputFile = toCrossChatInputFile(content.document?.document) ?: return null
            TdApi.InputMessageDocument(inputFile, null, true, formattedCaption)
        }
        is TdApi.MessageVideo -> {
            val v = content.video ?: return null
            val inputFile = toCrossChatInputFile(v.video) ?: return null
            TdApi.InputMessageVideo().apply {
                video = inputFile
                thumbnail = null
                duration = v.duration
                width = v.width
                height = v.height
                supportsStreaming = v.supportsStreaming
                caption = formattedCaption
                addedStickerFileIds = intArrayOf()
            }
        }
        is TdApi.MessagePhoto -> {
            val p = content.photo?.sizes?.lastOrNull { it != null } ?: return null
            val inputFile = toCrossChatInputFile(p.photo) ?: return null
            TdApi.InputMessagePhoto().apply {
                photo = inputFile
                thumbnail = null
                width = p.width
                height = p.height
                caption = formattedCaption
                addedStickerFileIds = intArrayOf()
            }
        }
        is TdApi.MessageAudio -> {
            val a = content.audio ?: return null
            val inputFile = toCrossChatInputFile(a.audio) ?: return null
            TdApi.InputMessageAudio(inputFile, null, a.duration, a.title.orEmpty(), a.performer.orEmpty(), formattedCaption)
        }
        is TdApi.MessageAnimation -> {
            val anim = content.animation ?: return null
            val inputFile = toCrossChatInputFile(anim.animation) ?: return null
            TdApi.InputMessageAnimation().apply {
                animation = inputFile
                thumbnail = null
                duration = anim.duration
                width = anim.width
                height = anim.height
                caption = formattedCaption
                addedStickerFileIds = intArrayOf()
            }
        }
        else -> null
    }

    private suspend fun sendCrossChatAndRegisterMeta(
        slot: String,
        destChatId: Long,
        request: TdApi.Function<out TdApi.Object>,
        sendMeta: PendingSendMeta
    ): TdApi.Object? = suspendCancellableCoroutine { continuation ->
        val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
        telegramClient.sendToSlot(slot, request) { result ->
            val msg = when (result) {
                is TdApi.Message -> result
                is TdApi.Messages -> result.messages?.firstOrNull()
                else -> null
            }
            if (msg != null && msg.chatId == destChatId && destChatId != 0L && msg.sendingState != null) {
                val key = SendKey(slot, destChatId, msg.id)
                pendingMessageSends.getOrPut(key) { kotlinx.coroutines.CompletableDeferred() }
                pendingSendMetaMap[key] = sendMeta
                recentlyCreatedMessageIds[destChatId to msg.id] = System.currentTimeMillis()
            }
            if (resumed.compareAndSet(false, true) && continuation.isActive) {
                runCatching { continuation.resume(result) }
            }
        }
    }

    private suspend fun sendCrossChatBatchAndRegisterMeta(
        slot: String,
        destChatId: Long,
        request: TdApi.Function<out TdApi.Object>,
        sendMetaByIndex: List<PendingSendMeta>
    ): TdApi.Object? = suspendCancellableCoroutine { continuation ->
        val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
        telegramClient.sendToSlot(slot, request) { result ->
            if (result is TdApi.Messages && destChatId != 0L) {
                val now = System.currentTimeMillis()
                result.messages?.forEachIndexed { pos, msg ->
                    val meta = sendMetaByIndex.getOrNull(pos)
                    if (msg != null && msg.chatId == destChatId && meta != null && msg.sendingState != null) {
                        val key = SendKey(slot, destChatId, msg.id)
                        pendingMessageSends.getOrPut(key) { kotlinx.coroutines.CompletableDeferred() }
                        pendingSendMetaMap[key] = meta
                        recentlyCreatedMessageIds[destChatId to msg.id] = now
                    }
                }
            }
            if (resumed.compareAndSet(false, true) && continuation.isActive) {
                runCatching { continuation.resume(result) }
            }
        }
    }

    private class JobPausedByGateException(
        val reason: String,
        val floodUntilMs: Long
    ) : Exception(reason)

    private data class ConfirmedCopyRecord(
        val idx: Int,
        val item: MoveCopyJobItem,
        val finalMsg: TdApi.Message,
        val tempMsgIdToReplace: Long?
    )

    private suspend fun runMoveCopyJob(jobId: String) {
        val initialJob = moveCopyJobStore.load(jobId) ?: return
        MoveCopyJobSession(jobId, initialJob).run()
    }

    /**
     * Modular per-job execution runner for durable Copy/Move jobs.
     * Splitting each phase into small focused suspend methods keeps Kotlin coroutine state
     * machines compact and prevents D8 release-mode IR optimization crashes.
     */
    private inner class MoveCopyJobSession(
        private val jobId: String,
        initialJob: MoveCopyJob
    ) {
        @Volatile
        private var currentJob: MoveCopyJob = initialJob
        private val slot: String = initialJob.slot.ifBlank { "default" }
        private val slotDao: DriveDao = accountDatabaseManager.getDatabase(slot).driveDao()
        private val jobMutex: kotlinx.coroutines.sync.Mutex =
            moveCopyJobMutexes.getOrPut(jobId) { kotlinx.coroutines.sync.Mutex() }
        private val kind: TransferRepository.BackgroundOpKind =
            if (initialJob.isCopy) TransferRepository.BackgroundOpKind.COPY else TransferRepository.BackgroundOpKind.MOVE

        private var journalDirty = false
        private var dirtyMutationCount = 0
        private var debouncedSaveJob: kotlinx.coroutines.Job? = null
        private val publishProgressLock = Any()
        private var lastPublishedOp: TransferRepository.BackgroundOpProgress? = null
        private var lastNonTerminalPublishMs = 0L
        private val activeSlowWaits = java.util.concurrent.atomic.AtomicInteger(0)
        private val manifestDirty = java.util.concurrent.atomic.AtomicBoolean(false)
        private val liveConfirmedCount = MoveCopyPipeline.MonotonicCounter(initialJob.confirmedCopyCount)
        private val liveConfirmedBytes = java.util.concurrent.atomic.AtomicLong(initialJob.displayDoneBytes)
        private val liveConfirmedIndices: MutableSet<Int> = java.util.Collections.synchronizedSet(
            HashSet<Int>().apply {
                initialJob.items.forEachIndexed { idx, it ->
                    if (it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.COPIED_AWAITING_DELETE) {
                        add(idx)
                    }
                }
            }
        )
        private val itemDispatchStartMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        @Volatile
        private var lastFloodWaveAtMs: Long = 0L
        @Volatile
        private var pausedByGate: Boolean = false
        @Volatile
        private var activeWindowStartMs = 0L
        private val currentFileNameRef = java.util.concurrent.atomic.AtomicReference("")
        private val rateEstimator = MoveCopyEngine.TransferRateEstimator(
            startedAtMs = System.currentTimeMillis(),
            initialCompleted = initialJob.confirmedCopyCount
        )
        @Volatile
        private var jobCtx: JobPacingContext = JobPacingContext(
            jobId = jobId,
            tier = if (savedMessagesChatId != 0L && initialJob.destChatId == savedMessagesChatId) {
                DestinationTier.OWN_PRIVATE
            } else {
                DestinationTier.PUBLIC
            }
        )
        private val deleteFlushMutex = kotlinx.coroutines.sync.Mutex()
        private val opened = mutableSetOf<Long>()
        private val chats = mutableMapOf<Long, TdApi.Chat>()
        private val sourceIds: Set<Long> = initialJob.items.map { it.sourceChatId }.toSet()
        private val involvesChannel: Boolean = (sourceIds + initialJob.destChatId).any { it != savedMessagesChatId }
        private val confirmCap = MoveCopyPipeline.AdaptiveConfirmCap(
            maxCap = MoveCopyPipeline.confirmCapFor(involvesChannel, initialJob.totalResumeCount > 0)
        )
        private val diagTracker = com.awd.teledrive.core.diagnostics.MoveCopyDiagnosticsTracker(
            isCopy = initialJob.isCopy,
            rawSlot = slot,
            sourceKind = if (sourceIds.any { it != savedMessagesChatId }) {
                com.awd.teledrive.core.diagnostics.LocationKind.CHANNEL
            } else if (initialJob.items.any { it.sourceVirtualId != "0" }) {
                com.awd.teledrive.core.diagnostics.LocationKind.FOLDER
            } else {
                com.awd.teledrive.core.diagnostics.LocationKind.SAVED
            },
            destKind = if (initialJob.destChatId != savedMessagesChatId) {
                com.awd.teledrive.core.diagnostics.LocationKind.CHANNEL
            } else if (initialJob.destVirtualId != "0") {
                com.awd.teledrive.core.diagnostics.LocationKind.FOLDER
            } else {
                com.awd.teledrive.core.diagnostics.LocationKind.SAVED
            },
            totalItems = initialJob.totalCount,
            totalBytes = initialJob.items.sumOf { it.size.coerceAtLeast(0L) },
            resumed = initialJob.totalResumeCount > 0,
            context = context,
            sampleNamesForHmac = initialJob.items.take(5).map { it.fileName }
        ).also { tracker ->
            val largeCnt = initialJob.items.count { it.size >= 50L * 1024L * 1024L }
            val splitCnt = initialJob.items.count { it.isSplit }
            tracker.recordLargeAndSplitCounts(largeCnt, splitCnt)
            moveCopyDiagInitStats.remove(jobId)?.let { (dedup, sameFolder, truncs) ->
                if (sameFolder > 0) tracker.recordDuplicateSkips(sameFolder, "skip_same_folder")
                else if (dedup > 0) tracker.recordDuplicateSkips(dedup, "dedup_selection")
                repeat(truncs) { tracker.recordChannelTruncation() }
            }
        }

        private fun isSameAccount(): Boolean =
            accountDatabaseManager.activeSlotId.value.ifBlank { "default" } == slot

        private fun isCancelled(): Boolean = jobId in cancelledMoveCopyJobIds || pausedByGate

        private fun onSmoothItemConfirmed(idx: Int, confirmLatencyMs: Long) {
            if (isCancelled() || !isSameAccount()) return
            telegramSendGate.recordConfirmedItem(
                slot = slot,
                jobCtx = jobCtx,
                confirmLatencyMs = confirmLatencyMs,
                confirmedItemsInBatch = 1
            )
            if (liveConfirmedIndices.add(idx)) {
                val itemSize = currentJob.items.getOrNull(idx)?.size?.coerceAtLeast(0L) ?: 0L
                val nextCount = liveConfirmedIndices.size.coerceIn(0, currentJob.totalCount)
                liveConfirmedCount.advanceTo(nextCount)
                if (itemSize > 0L) {
                    liveConfirmedBytes.addAndGet(itemSize)
                }
                publishProgress(currentJob, forceEmit = true)
            }
        }

        private fun handleFloodSignal(retryAfterSec: Int, source: String) {
            val now = System.currentTimeMillis()
            val isSameWave = (now - lastFloodWaveAtMs) < 2_500L
            lastFloodWaveAtMs = now
            confirmCap.recordFloodWait()
            val verdict = telegramSendGate.recordFloodWait(
                slot = slot,
                destChatId = currentJob.destChatId,
                serverRetryAfterSec = retryAfterSec,
                jobCtx = if (isSameWave) null else jobCtx,
                source = source,
                nowMs = now
            )
            if (!isSameWave) {
                diagTracker.recordError("FLOOD_WAIT", 429, rateLimitSec = retryAfterSec)
                diagTracker.recordRetry(verdict.totalWaitSec * 1000L)
            }
            if (verdict.shouldPauseJob || jobCtx.floodLimitExceeded) {
                val reason = verdict.pauseReason.ifBlank {
                    "Paused to protect your Telegram account · wait ${TelegramSendGate.formatWaitCountdown(verdict.totalWaitSec)}."
                }
                throw JobPausedByGateException(reason, verdict.floodUntilMs)
            }
        }

        private fun handlePeerFlood(): Nothing {
            val msg = telegramSendGate.recordPeerFlood(slot, jobCtx)
            diagTracker.recordError("PEER_FLOOD", 400)
            throw JobPausedByGateException(msg, System.currentTimeMillis() + 24L * 3600L * 1000L)
        }

        private suspend fun reserveAndWaitForSend(itemCount: Int) {
            while (true) {
                awaitNetworkAndFloodGate(0L, currentJob.destChatId)
                val reservation = telegramSendGate.reserveForItems(
                    slot = slot,
                    destChatId = currentJob.destChatId,
                    itemCount = itemCount.coerceAtLeast(1),
                    jobCtx = jobCtx
                )
                if (reservation.floodWaitStatus != null) {
                    continue
                }
                var remainingMs = reservation.waitMs
                while (remainingMs > 0L) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (isCancelled() || !isSameAccount()) {
                        throw kotlinx.coroutines.CancellationException("Move/Copy stopped while pacing")
                    }
                    val activeWait = telegramSendGate.activeWaitStatus(slot)
                    if (activeWait != null) {
                        break
                    }
                    val stepMs = minOf(remainingMs, 1_000L)
                    kotlinx.coroutines.delay(stepMs)
                    remainingMs -= stepMs
                }
                // Check #2: verify no flood arrived during pacing sleep before taking send permit
                awaitNetworkAndFloodGate(0L, currentJob.destChatId)
                return
            }
        }

        private suspend fun reserveAndWaitControlRpc(weightItems: Int = 1) {
            awaitNetworkAndFloodGate(0L, currentJob.destChatId)
            val waitMs = telegramSendGate.reserveControlRpcDelayMs(
                slot = slot,
                destChatId = currentJob.destChatId,
                tier = jobCtx.tier,
                weightItems = weightItems
            )
            if (waitMs > 0L) {
                kotlinx.coroutines.delay(minOf(waitMs, 5_000L))
            }
            awaitNetworkAndFloodGate(0L, currentJob.destChatId)
        }

        private suspend fun pauseJobCleanly(reason: String, floodUntilMs: Long) {
            pausedByGate = true
            runCatching { flushJournalNow() }
            val paused = currentJob.copy(
                status = MoveCopyJobStatus.PAUSED_ERROR,
                pausedDueToCrash = false,
                pauseReason = reason,
                floodUntilMs = floodUntilMs
            )
            currentJob = paused
            runCatching { moveCopyJobStore.save(paused) }
            showPaused(paused)
            transferRepository.removeBackgroundOp(jobId)
            CrashLog.record("move paused_by_gate reason=${reason.take(80)} floodUntil=$floodUntilMs")
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
            }
        }

        private fun publishProgress(
            job: MoveCopyJob,
            waitingNet: Boolean = false,
            floodSec: Int = 0,
            coolDownSec: Int = 0,
            waitingPacing: Boolean = activeSlowWaits.get() > 0,
            forceEmit: Boolean = false
        ) {
            if (isCancelled() || !isSameAccount()) return
            // Beta.6 smooth Q3=A progress: per-item confirmed count (1->2->3) and FILE-COUNT percentage.
            val done = liveConfirmedCount.advanceTo(job.confirmedCopyCount).coerceIn(0, job.totalCount)
            val totalBytes = job.totalBytes
            val doneBytes = liveConfirmedBytes.updateAndGet { prev -> maxOf(prev, job.displayDoneBytes) }
                .coerceIn(0L, totalBytes)
            val cleanAllDone = job.isComplete && job.doneCount == job.totalCount && job.skippedCount == 0
            val pct = when {
                cleanAllDone -> 100
                job.totalCount > 0 -> OperationProgressStore.floorCountPercent(done, job.totalCount).coerceIn(0, 99)
                else -> 0
            }
            val frac = when {
                cleanAllDone -> 1f
                job.totalCount > 0 -> (done.toFloat() / job.totalCount.toFloat()).coerceIn(0f, 0.99f)
                else -> 0f
            }
            val indeterminate = !job.isComplete && job.totalCount <= 0
            val (obsRate, _) = rateEstimator.estimate(done, job.totalCount, System.currentTimeMillis())
            val remaining = (job.totalCount - done).coerceAtLeast(0)
            val honestEta = if (remaining > 0 && !job.isSameChatMove) {
                telegramSendGate.estimateRemainingSec(slot, job.destChatId, remaining, jobCtx)
            } else {
                0
            }
            val next = TransferRepository.BackgroundOpProgress(
                opId = job.jobId,
                slot = slot,
                kind = kind,
                destLabel = job.destLabel,
                completed = done,
                total = job.totalCount,
                waitingForNetwork = waitingNet,
                waitingFloodSec = floodSec,
                waitingCoolDownSec = coolDownSec,
                waitingTelegramPacing = waitingPacing && !waitingNet && floodSec <= 0 && coolDownSec <= 0,
                startedAtMs = job.createdAt,
                currentFileName = currentFileNameRef.get().orEmpty(),
                skippedCount = job.skippedCount,
                itemsPerSec = obsRate,
                etaSeconds = honestEta,
                completedBytes = doneBytes,
                totalBytes = totalBytes,
                percentageOverride = pct,
                progressFractionOverride = frac,
                isIndeterminate = indeterminate,
                phase = OperationPhase.RUNNING
            )
            val shouldEmit = synchronized(publishProgressLock) {
                if (!forceEmit && next == lastPublishedOp) return@synchronized false
                val prev = lastPublishedOp
                // NEVER drop a count increment (1->2->3) or countdown tick in the throttle!
                val countOrStatusChanged = forceEmit || prev == null ||
                    prev.completed != next.completed ||
                    prev.skippedCount != next.skippedCount ||
                    prev.waitingForNetwork != next.waitingForNetwork ||
                    prev.waitingFloodSec != next.waitingFloodSec ||
                    prev.waitingCoolDownSec != next.waitingCoolDownSec ||
                    prev.waitingTelegramPacing != next.waitingTelegramPacing ||
                    job.isComplete ||
                    next.completed >= next.total
                val now = System.currentTimeMillis()
                if (!countOrStatusChanged && now - lastNonTerminalPublishMs < 250L) {
                    return@synchronized false
                }
                lastPublishedOp = next
                lastNonTerminalPublishMs = now
                true
            }
            if (shouldEmit) {
                transferRepository.updateBackgroundOp(next)
            }
        }

        private fun setSlowWait(active: Boolean) {
            val count = if (active) {
                activeSlowWaits.incrementAndGet()
            } else {
                activeSlowWaits.updateAndGet { prev -> (prev - 1).coerceAtLeast(0) }
            }
            if ((active && count == 1) || (!active && count == 0)) {
                publishProgress(currentJob, forceEmit = true)
            }
        }

        private suspend fun <T> withSlowPacingIndicator(delayMs: Long = 5_000L, block: suspend () -> T): T {
            var marked = false
            val watcher = scope.launch {
                kotlinx.coroutines.delay(delayMs)
                marked = true
                setSlowWait(true)
            }
            return try {
                block()
            } finally {
                watcher.cancel()
                if (marked) setSlowWait(false)
            }
        }

        private suspend fun flushJournalNow() {
            val callerJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            jobMutex.withLock {
                val pending = debouncedSaveJob
                debouncedSaveJob = null
                if (pending != callerJob) {
                    pending?.cancel()
                }
                if (journalDirty && !isCancelled()) {
                    moveCopyJobStore.save(currentJob)
                    journalDirty = false
                    dirtyMutationCount = 0
                }
            }
        }

        private suspend fun mutateJob(immediate: Boolean = true, transform: (MoveCopyJob) -> MoveCopyJob): MoveCopyJob {
            return jobMutex.withLock {
                val updated = transform(currentJob)
                currentJob = updated
                dirtyMutationCount++
                if (immediate || dirtyMutationCount >= MoveCopyPipeline.JOURNAL_COALESCE_BATCH_MUTATIONS) {
                    debouncedSaveJob?.cancel()
                    debouncedSaveJob = null
                    journalDirty = true
                    moveCopyJobStore.save(updated)
                    journalDirty = false
                    dirtyMutationCount = 0
                } else {
                    journalDirty = true
                    if (debouncedSaveJob?.isActive != true) {
                        debouncedSaveJob = scope.launch {
                            try {
                                kotlinx.coroutines.delay(MoveCopyPipeline.JOURNAL_COALESCE_INTERVAL_MS)
                                flushJournalNow()
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.w("DriveRepo", "Debounced journal flush failed for $jobId: ${t.message}", t)
                            }
                        }
                    }
                }
                publishProgress(updated)
                updated
            }
        }

        private suspend fun updateItemAt(
            index: Int,
            immediate: Boolean = true,
            transform: (MoveCopyJobItem) -> MoveCopyJobItem
        ): MoveCopyJob {
            return mutateJob(immediate = immediate) { job ->
                val nextItems = job.items.toMutableList()
                nextItems[index] = transform(nextItems[index])
                job.copy(items = nextItems)
            }
        }

        private suspend fun skipItemWithReason(
            index: Int,
            kindErr: MoveCopyErrorKind,
            reason: String,
            immediate: Boolean = false
        ) {
            updateItemAt(index, immediate = immediate) {
                it.copy(
                    state = MoveCopyItemState.SKIPPED,
                    sentAtMs = 0L,
                    errorKind = kindErr,
                    errorReason = reason
                )
            }
        }

        private suspend fun awaitNetworkAndFloodGate(sourceChatId: Long = 0L, destChatId: Long = currentJob.destChatId) {
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (isCancelled()) throw kotlinx.coroutines.CancellationException("Move/Copy cancelled")
                if (!isSameAccount()) throw kotlinx.coroutines.CancellationException("Account switched")
                if (jobCtx.peerFloodHit) {
                    throw JobPausedByGateException(
                        "Stopped to protect your Telegram account (PEER_FLOOD). Check @SpamBot and pause bulk operations for 24+ hours.",
                        System.currentTimeMillis() + 24L * 3600L * 1000L
                    )
                }
                if (jobCtx.floodLimitExceeded) {
                    val rem = telegramSendGate.activeWaitStatus(slot)?.remainingSec ?: 60
                    throw JobPausedByGateException(
                        "Paused after ${TelegramSendGate.MAX_AUTO_FLOOD_RESUMES_PER_JOB} Telegram rate limits to protect your account (wait ${TelegramSendGate.formatWaitCountdown(rem)}).",
                        telegramSendGate.floodUntilMs(slot)
                    )
                }
                if (!tdConnectionReady) {
                    publishProgress(currentJob, waitingNet = true, floodSec = 0, coolDownSec = 0, forceEmit = true)
                    val reconnected = withTimeoutOrNull(10_000L) {
                        moveCopyConnectionFlow.first { it }
                    }
                    if (reconnected == null) {
                        val authProbe = withTimeoutOrNull(8_000L) {
                            sendForAccount(slot, TdApi.GetAuthorizationState())
                        }
                        if (authProbe is TdApi.AuthorizationStateReady) {
                            tdConnectionReady = true
                            moveCopyConnectionFlow.value = true
                        }
                    }
                    if (isCancelled() || !isSameAccount()) {
                        throw kotlinx.coroutines.CancellationException("Stopped while waiting for network")
                    }
                    publishProgress(currentJob, waitingNet = !tdConnectionReady, floodSec = 0, coolDownSec = 0, forceEmit = true)
                    continue
                }
                val wait = telegramSendGate.activeWaitStatus(slot)
                if (wait != null && wait.remainingSec > 0) {
                    jobCtx.lastCountdownSource = wait.source
                    // Q2=A: Auto-resume flood waits <= 30m; pause cleanly if > 30m
                    if (!wait.isCoolDown && wait.remainingSec > TelegramSendGate.AUTO_RESUME_MAX_WAIT_SEC) {
                        throw JobPausedByGateException(
                            "Paused to protect your account · Telegram wait ${TelegramSendGate.formatWaitCountdown(wait.remainingSec)} (resume once countdown finishes).",
                            wait.untilEpochMs
                        )
                    }
                    if (wait.isCoolDown) {
                        publishProgress(currentJob, waitingNet = false, floodSec = 0, coolDownSec = wait.remainingSec, forceEmit = true)
                    } else {
                        publishProgress(currentJob, waitingNet = false, floodSec = wait.remainingSec, coolDownSec = 0, forceEmit = true)
                    }
                    val remMs = (wait.untilEpochMs - System.currentTimeMillis()).coerceAtLeast(1L)
                    kotlinx.coroutines.delay(minOf(remMs, 1_000L))
                    continue
                }
                return
            }
        }

        private suspend fun flushCloudManifestConfirmed() {
            if (!isSameAccount() || savedMessagesChatId == 0L) return
            saveLocalManifest()
            if (!cloudManifestLoaded) {
                saveCloudManifest()
                return
            }
            cloudSaveJob?.cancel()
            cloudSaveJob = null
            for (tryIdx in 0 until 2) {
                if (!isSameAccount()) return
                val ok = runCatching {
                    withTimeoutOrNull(75_000L) {
                        cloudManifestFetchMutex.withLock {
                            if (!isSameAccount() || !cloudManifestLoaded) return@withLock false
                            writeCloudManifestNow()
                            true
                        }
                    } == true
                }.getOrDefault(false)
                if (ok) return
                kotlinx.coroutines.delay(1_000L)
            }
            if (isSameAccount()) saveCloudManifest()
        }

        suspend fun run() {
            if (!isSameAccount() || isCancelled()) return

            val progressHeartbeatJob = scope.launch {
                while (!isCancelled() && isSameAccount()) {
                    kotlinx.coroutines.delay(1_000L)
                    val wait = if (!currentJob.isSameChatMove) telegramSendGate.activeWaitStatus(slot) else null
                    publishProgress(
                        job = currentJob,
                        floodSec = if (wait != null && !wait.isCoolDown) wait.remainingSec else 0,
                        coolDownSec = if (wait != null && wait.isCoolDown) wait.remainingSec else 0,
                        forceEmit = false
                    )
                }
            }

            CrashLog.record("move copy=${currentJob.isCopy} count=${currentJob.totalCount} sourceChannel=${sourceIds.any { it != savedMessagesChatId }} destChannel=${currentJob.destChatId != savedMessagesChatId} stage=start")
            publishProgress(currentJob, forceEmit = true)
            startTransferService()

            try {
                if (currentJob.isSameChatMove) {
                    runJobStages()
                } else {
                    val slotQueue = moveCopySlotQueueMutexes.getOrPut(slot) { kotlinx.coroutines.sync.Mutex() }
                    slotQueue.withLock {
                        if (!isCancelled() && isSameAccount()) {
                            runJobStages()
                        }
                    }
                }
            } catch (paused: JobPausedByGateException) {
                pauseJobCleanly(paused.reason, paused.floodUntilMs)
            } finally {
                progressHeartbeatJob.cancel()
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    val openWindowStart = activeWindowStartMs
                    if (openWindowStart > 0L) {
                        activeWindowStartMs = 0L
                        diagTracker.recordWindowBarrierWait(System.currentTimeMillis() - openWindowStart)
                    }
                    opened.forEach { id -> telegramClient.sendToSlot(slot, TdApi.CloseChat(id)) {} }
                    runCatching { telegramSendGate.flushPersistence(slot) }
                    val observedPeak = maxOf(jobCtx.observedPeakConcurrency, confirmCap.peakObserved())
                    diagTracker.recordGateSnapshot(
                        tier = jobCtx.tier.wireName,
                        rateIps = jobCtx.adaptiveBurstRatePerSec,
                        observedPeakConc = observedPeak,
                        floodServerSec = jobCtx.lastFloodWaitServerSec,
                        floodUntilMs = jobCtx.lastFloodUntilMs,
                        resumeRateIps = jobCtx.lastResumeRatePerSec,
                        itemsBeforeFlood = jobCtx.itemsDispatchedBeforeFirstFlood,
                        countdownSource = jobCtx.lastCountdownSource
                    )
                    CrashLog.record("move stage=end done=${currentJob.doneCount} skipped=${currentJob.skippedCount} tier=${jobCtx.tier.wireName} peakConc=$observedPeak")
                    val finalOutcome = when {
                        jobId in cancelledMoveCopyJobIds -> com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL
                        currentJob.isComplete && currentJob.skippedCount == 0 -> com.awd.teledrive.core.diagnostics.OpOutcome.OK
                        currentJob.doneCount > 0 -> com.awd.teledrive.core.diagnostics.OpOutcome.PARTIAL
                        else -> com.awd.teledrive.core.diagnostics.OpOutcome.FAIL
                    }
                    val problemNames = currentJob.items
                        .filter { it.state == MoveCopyItemState.SKIPPED || it.errorReason != null }
                        .map { it.fileName }
                    diagTracker.finish(
                        outcome = finalOutcome,
                        successCount = currentJob.doneCount,
                        failCount = currentJob.skippedCount,
                        skipCount = currentJob.skippedCount,
                        cancelDoneCount = currentJob.doneCount,
                        confirmedBytes = currentJob.doneBytes,
                        problemNamesForHmac = problemNames
                    )
                    if (!currentJob.isComplete && jobId !in cancelledMoveCopyJobIds) {
                        runCatching { flushJournalNow() }
                    } else {
                        debouncedSaveJob?.cancel()
                    }
                }
            }
        }

        private suspend fun runJobStages() {
            diagTracker.markStage("warmup")
            var tPhase = System.currentTimeMillis()
            warmUpChatsBestEffort()
            diagTracker.recordPhase("warmup", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("same_chat_local")
            tPhase = System.currentTimeMillis()
            if (!commitSameChatBatchLocally()) return
            diagTracker.recordPhase("same_chat_local", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("split_skips")
            markIncompleteSplitSkips()

            diagTracker.markStage("caption_sync")
            tPhase = System.currentTimeMillis()
            syncSameChatCaptions()
            diagTracker.recordPhase("caption_sync", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("reconcile")
            tPhase = System.currentTimeMillis()
            reconcileAwaitingDeleteOnResume()
            diagTracker.recordPhase("reconcile", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("split_groups")
            tPhase = System.currentTimeMillis()
            processSplitGroupItems()
            diagTracker.recordPhase("split_groups", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("cross_chat")
            tPhase = System.currentTimeMillis()
            processCrossChatPipeline()
            diagTracker.recordPhase("cross_chat", System.currentTimeMillis() - tPhase, ok = currentJob.doneCount, fail = currentJob.skippedCount)

            diagTracker.markStage("delete_source")
            tPhase = System.currentTimeMillis()
            flushRemainingCrossChatDeletes()
            diagTracker.recordPhase("delete_source", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("manifest_flush")
            tPhase = System.currentTimeMillis()
            if (manifestDirty.get()) {
                if (currentJob.isSameChatMove) {
                    saveCloudManifest()
                } else {
                    flushCloudManifestConfirmed()
                }
            }
            diagTracker.recordPhase("manifest_flush", System.currentTimeMillis() - tPhase)

            diagTracker.markStage("finalize")
            finalizeIfComplete()
        }

        private suspend fun warmUpChatsBestEffort() {
            val destId = currentJob.destChatId
            if (involvesChannel) {
                for (id in sourceIds + destId) {
                    if (isCancelled() || !isSameAccount()) break
                    val chat = withTimeoutOrNull(4_000L) { sendForAccount(slot, TdApi.GetChat(id)) } as? TdApi.Chat
                    if (chat != null) {
                        chats[id] = chat
                    } else if (id == savedMessagesChatId) {
                        withTimeoutOrNull(4_000L) { sendForAccount(slot, TdApi.CreatePrivateChat(id, true)) }
                    }
                    val openRes = withTimeoutOrNull(4_000L) { sendForAccount(slot, TdApi.OpenChat(id)) }
                    if (openRes is TdApi.Ok) {
                        opened.add(id)
                    } else {
                        Log.w("DriveRepo", "Best-effort OpenChat($id) returned $openRes; proceeding with per-item execution")
                    }
                }
            }
            // Classify destination tier accurately (fail-safe PUBLIC when metadata unavailable).
            val destChat = chats[destId] ?: if (destId != savedMessagesChatId) {
                withTimeoutOrNull(4_000L) { sendForAccount(slot, TdApi.GetChat(destId)) } as? TdApi.Chat
            } else null
            val isPrivateChat: Boolean? = when (destChat?.type) {
                is TdApi.ChatTypePrivate, is TdApi.ChatTypeSecret -> true
                is TdApi.ChatTypeSupergroup, is TdApi.ChatTypeBasicGroup -> false
                null -> if (savedMessagesChatId != 0L && destId == savedMessagesChatId) true else null
                else -> null
            }
            val hasPublicUsername: Boolean? = when (val t = destChat?.type) {
                is TdApi.ChatTypePrivate, is TdApi.ChatTypeSecret -> false
                is TdApi.ChatTypeBasicGroup -> false
                is TdApi.ChatTypeSupergroup -> {
                    val sg = withTimeoutOrNull(4_000L) {
                        sendForAccount(slot, TdApi.GetSupergroup(t.supergroupId))
                    } as? TdApi.Supergroup
                    sg?.let { it.usernames?.activeUsernames?.isNotEmpty() == true }
                }
                else -> if (savedMessagesChatId != 0L && destId == savedMessagesChatId) false else null
            }
            val tier = TelegramSendGate.classifyDestination(
                destChatId = destId,
                savedMessagesChatId = savedMessagesChatId,
                isPrivateChat = isPrivateChat,
                hasPublicUsername = hasPublicUsername
            )
            jobCtx = JobPacingContext(jobId = jobId, tier = tier).apply {
                if (currentJob.totalResumeCount > 0) {
                    burstDisabledForJob = true
                    postFloodBatchCap = minOf(4, tier.maxBatchSize)
                }
            }
            CrashLog.record("move stage=warmup chats=${chats.size} opened=${opened.size} tier=${tier.wireName}")
        }

        private suspend fun commitSameChatBatchLocally(): Boolean {
            if (currentJob.isCopy || currentJob.sameChatBatchedLocally) return true
            if (!isSameAccount()) return false
            val sameChatIndices = currentJob.items.indices.filter { idx ->
                val item = currentJob.items[idx]
                item.state == MoveCopyItemState.PENDING && item.sourceChatId == currentJob.destChatId
            }
            if (sameChatIndices.isEmpty()) {
                mutateJob(immediate = true) { it.copy(sameChatBatchedLocally = true) }
                return true
            }
            diagTracker.recordSameChatLocalUsed()

            val slotSavedChatId = savedMessagesChatId
            val groupedByChatAndVf = sameChatIndices.groupBy { idx ->
                val item = currentJob.items[idx]
                item.sourceChatId to currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
            }
            for ((key, indices) in groupedByChatAndVf) {
                val (chatId, targetVf) = key
                val ids = indices.map { currentJob.items[it].sourceMessageId }
                slotDao.batchUpdateVirtualParentInChat(chatId, ids, targetVf)
            }
            val slotPrefsName = if (slot == "default") "teledrive_manifest_store" else "teledrive_manifest_store_$slot"
            val editor = context.getSharedPreferences(slotPrefsName, Context.MODE_PRIVATE).edit()
            for (idx in sameChatIndices) {
                val item = currentJob.items[idx]
                val cleanVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
                val isSavedChat = item.sourceChatId == slotSavedChatId && slotSavedChatId != 0L
                if (item.fileName.isNotBlank()) {
                    editor.putString("file_rename_${item.sourceChatId}_${item.sourceMessageId}", item.fileName)
                    if (isSavedChat) editor.putString("file_rename_0_${item.sourceMessageId}", item.fileName)
                }
                editor.putString("file_vf_${item.sourceChatId}_${item.sourceMessageId}", cleanVf)
                if (isSavedChat) editor.putString("file_vf_0_${item.sourceMessageId}", cleanVf)
                if (item.originalTimestamp > 0L) {
                    editor.putLong("file_otime_${item.sourceChatId}_${item.sourceMessageId}", item.originalTimestamp)
                    if (isSavedChat) editor.putLong("file_otime_0_${item.sourceMessageId}", item.originalTimestamp)
                }
            }
            editor.apply()

            val oldMetaIdsToDelete = ArrayList<Long>()
            if (isSameAccount()) {
                val movedAt = System.currentTimeMillis()
                synchronized(manifestLock) {
                    if (isSameAccount()) {
                        val cur = currentManifest
                        val updatedMappings = cur.fileMappings.toMutableMap()
                        val updatedFileMetaIds = cur.fileMetadataIds.toMutableMap()
                        val updatedMarks = currentItems(cur).toMutableMap()
                        for (idx in sameChatIndices) {
                            val item = currentJob.items[idx]
                            val cleanVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
                            val key = fileMarkKey(item.sourceChatId, item.sourceMessageId)
                            updatedMarks[key] = ItemMarksLogic.placed(updatedMarks[key], cleanVf, movedAt)
                            if (item.sourceChatId == slotSavedChatId && slotSavedChatId != 0L) {
                                val msgIdStr = item.sourceMessageId.toString()
                                updatedMappings[msgIdStr] = cleanVf
                                updatedFileMetaIds.remove(msgIdStr)?.takeIf { it != 0L }?.let { oldMetaIdsToDelete.add(it) }
                            }
                        }
                        val compactedMarks = ItemMarksLogic.compact(updatedMarks)
                        currentManifest = cur.copy(
                            stateVersion = 2,
                            items = compactedMarks,
                            trashedFileIds = ItemMarksLogic.trashedFiles(compactedMarks),
                            trashedFolderIds = ItemMarksLogic.trashedFolders(compactedMarks),
                            fileMappings = updatedMappings,
                            fileMetadataIds = updatedFileMetaIds,
                            updatedAt = maxOf(cur.updatedAt, System.currentTimeMillis() / 1000)
                        )
                        saveLocalManifest()
                    }
                }
                if (oldMetaIdsToDelete.isNotEmpty() && slotSavedChatId != 0L && telegramSendGate.activeWaitStatus(slot) == null) {
                    oldMetaIdsToDelete.chunked(100).forEach { chunk ->
                        telegramClient.sendToSlot(slot, TdApi.DeleteMessages(slotSavedChatId, chunk.toLongArray(), true)) {}
                    }
                }
                // F8 fix: Saved<->Saved Move commits local Room + prefs + local manifest synchronously
                // and schedules cloud manifest upload asynchronously (respecting global flood gate) so
                // same-chat moves finish instantaneously (<200ms) even if Telegram is in flood wait.
                saveCloudManifest()
            }

            val skipBlockingCaptionSync = MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(sameChatIndices.size) ||
                telegramSendGate.activeWaitStatus(slot) != null
            val nextSameChatState = if (skipBlockingCaptionSync) MoveCopyItemState.DONE else MoveCopyItemState.PENDING_CAPTION_SYNC
            mutateJob(immediate = true) { job ->
                val nextItems = job.items.toMutableList()
                for (idx in sameChatIndices) {
                    nextItems[idx] = nextItems[idx].copy(state = nextSameChatState)
                }
                job.copy(sameChatBatchedLocally = true, items = nextItems)
            }
            return true
        }

        private suspend fun markIncompleteSplitSkips() {
            val splitSkipIndices = currentJob.items.indices.filter { idx ->
                MoveCopyQueuePlanner.classifyItem(currentJob.items[idx], currentJob.isCopy, currentJob.destChatId) ==
                    MoveCopyQueuePlanner.ResumeAction.SKIP_UNSUPPORTED_SPLIT
            }
            if (splitSkipIndices.isEmpty()) return
            if (isSameAccount()) skippedSplits.update { old -> old + splitSkipIndices.map { currentJob.items[it].fileName } }
            mutateJob(immediate = true) { job ->
                val nextItems = job.items.toMutableList()
                for (idx in splitSkipIndices) {
                    nextItems[idx] = nextItems[idx].copy(
                        state = MoveCopyItemState.SKIPPED,
                        errorKind = MoveCopyErrorKind.UNSUPPORTED_SPLIT,
                        errorReason = "Split file metadata incomplete (source kept intact)"
                    )
                }
                job.copy(items = nextItems)
            }
        }

        private suspend fun prefetchMessages(indices: List<Int>): HashMap<Pair<Long, Long>, TdApi.Message> {
            val map = HashMap<Pair<Long, Long>, TdApi.Message>(indices.size)
            val missingIndices = ArrayList<Int>(indices.size)
            for (idx in indices) {
                val item = currentJob.items[idx]
                val cached = channelScanPrefetchCache[item.sourceChatId to item.sourceMessageId]
                if (cached != null) {
                    map[item.sourceChatId to item.sourceMessageId] = cached
                } else {
                    missingIndices.add(idx)
                }
            }
            if (missingIndices.isEmpty()) return map
            val byChat = missingIndices.groupBy { currentJob.items[it].sourceChatId }
            for ((srcChatId, chatIndices) in byChat) {
                for (chunk in chatIndices.chunked(MoveCopyQueuePlanner.PREFETCH_WINDOW_SIZE)) {
                    val ids = chunk.map { currentJob.items[it].sourceMessageId }.distinct().toLongArray()
                    // F10 fix: on GetMessages 429, close global gate, wait out flood, and retry batched
                    // GetMessages (max 3 tries) instead of returning empty map & exploding to N single calls!
                    for (prefetchTry in 0 until 3) {
                        awaitNetworkAndFloodGate(srcChatId, currentJob.destChatId)
                        val res = withTimeoutOrNull(30_000L) {
                            sendForAccount(slot, TdApi.GetMessages(srcChatId, ids))
                        }
                        when (res) {
                            is TdApi.Messages -> {
                                res.messages?.forEach { m ->
                                    if (m != null) {
                                        map[srcChatId to m.id] = m
                                        channelScanPrefetchCache[srcChatId to m.id] = m
                                    }
                                }
                                break
                            }
                            is TdApi.Error -> {
                                if (com.awd.teledrive.core.TdErrors.isPeerFlood(res.message)) {
                                    handlePeerFlood()
                                }
                                val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(res.code, res.message)
                                if (retrySec != null) {
                                    handleFloodSignal(retrySec, "prefetch_429")
                                    continue
                                }
                                break
                            }
                            else -> break
                        }
                    }
                }
            }
            return map
        }

        private suspend fun syncSameChatCaptions() {
            val captionSyncIndices = currentJob.items.indices.filter { idx ->
                MoveCopyQueuePlanner.classifyItem(currentJob.items[idx], currentJob.isCopy, currentJob.destChatId) ==
                    MoveCopyQueuePlanner.ResumeAction.SYNC_CAPTION
            }
            if (captionSyncIndices.isEmpty()) return
            if (MoveCopyQueuePlanner.shouldSkipBlockingSameChatCaptionSync(captionSyncIndices.size)) {
                flushCloudManifestConfirmed()
                mutateJob(immediate = true) { job ->
                    val nextItems = job.items.toMutableList()
                    for (idx in captionSyncIndices) nextItems[idx] = nextItems[idx].copy(state = MoveCopyItemState.DONE)
                    job.copy(items = nextItems)
                }
                return
            }

            val prefetchedSameChat = prefetchMessages(captionSyncIndices)
            val captionPacer = MoveCopyQueuePlanner.AdaptiveRatePacer(MoveCopyQueuePlanner.PacingProfile.SAME_CHAT_CAPTION_EDIT)
            var rateLimitedCaptionSync = false
            for (idx in captionSyncIndices) {
                if (isCancelled() || !isSameAccount()) break
                val item = currentJob.items[idx]
                if (item.state == MoveCopyItemState.DONE || item.state == MoveCopyItemState.SKIPPED) continue
                currentFileNameRef.set(item.fileName)
                if (rateLimitedCaptionSync) {
                    updateItemAt(idx, immediate = false) { it.copy(state = MoveCopyItemState.DONE) }
                    continue
                }
                try {
                    awaitNetworkAndFloodGate(item.sourceChatId, currentJob.destChatId)
                    val msgObj = prefetchedSameChat[item.sourceChatId to item.sourceMessageId]
                        ?: withTimeoutOrNull(15_000L) {
                            sendForAccount(slot, TdApi.GetMessage(item.sourceChatId, item.sourceMessageId))
                        } as? TdApi.Message
                    if (msgObj == null) {
                        updateItemAt(idx, immediate = false) { it.copy(state = MoveCopyItemState.DONE) }
                        continue
                    }
                    val existingCaption = extractTdCaption(msgObj)
                    val updatedCaption = MoveCopyEngine.fitCaptionPreservingMarkers(
                        buildTargetCaption(
                            existingCaption,
                            item.fileName,
                            currentJob.effectiveDestVirtualIdFor(item),
                            item.isEncrypted,
                            item.originalTimestamp
                        )
                    )
                    if (updatedCaption != existingCaption) {
                        val waitMs = captionPacer.reserveDelayMs(System.currentTimeMillis())
                        if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
                        val rpcStartMs = System.currentTimeMillis()
                        val editRes = withTimeoutOrNull(20_000L) {
                            sendForAccount(
                                slot,
                                TdApi.EditMessageCaption(
                                    item.sourceChatId,
                                    item.sourceMessageId,
                                    null,
                                    TdApi.FormattedText(updatedCaption, emptyArray()),
                                    false
                                )
                            )
                        }
                        when (editRes) {
                            is TdApi.Message -> captionPacer.recordSuccess(System.currentTimeMillis() - rpcStartMs)
                            is TdApi.Error -> {
                                if (com.awd.teledrive.core.TdErrors.retryAfterSec(editRes.code, editRes.message) != null) {
                                    rateLimitedCaptionSync = true
                                }
                            }
                            else -> rateLimitedCaptionSync = true
                        }
                    }
                    updateItemAt(idx, immediate = false) { it.copy(state = MoveCopyItemState.DONE) }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w("DriveRepo", "Same-chat caption sync best-effort skip for index $idx in $jobId: ${t.message}")
                    runCatching { updateItemAt(idx, immediate = false) { it.copy(state = MoveCopyItemState.DONE) } }
                }
            }
            flushJournalNow()
        }

        private suspend fun flushConfirmedSourceDeletes(minBatchSize: Int): Int {
            return deleteFlushMutex.withLock {
                val awaiting = currentJob.items.indices.filter {
                    val itItem = currentJob.items[it]
                    itItem.state == MoveCopyItemState.COPIED_AWAITING_DELETE && (itItem.destMessageId ?: 0L) > 0L
                }
                if (awaiting.size < minBatchSize || awaiting.isEmpty()) return@withLock 0
                CrashLog.record("move stage=delete checkpoint count=${awaiting.size}")
                flushJournalNow()
                var totalConfirmedDeleted = 0
                val grouped = awaiting.groupBy { currentJob.items[it].sourceChatId }
                val slotSavedChatId = savedMessagesChatId
                for ((srcChatId, indices) in grouped) {
                    for (chunk in indices.chunked(100)) {
                        val ids = chunk.map { currentJob.items[it].sourceMessageId }.distinct()
                        val confirmedGone = confirmSourceDeleteChunk(srcChatId, ids)
                        if (confirmedGone.isEmpty()) continue
                        totalConfirmedDeleted += confirmedGone.size

                        confirmedGone.toList().chunked(500).forEach { delIds ->
                            slotDao.deleteItemsByIdsInChat(srcChatId, delIds)
                        }
                        pruneDeletedSourceManifestKeys(srcChatId, slotSavedChatId, confirmedGone)

                        val confirmedIndexSet = chunk.filter { currentJob.items[it].sourceMessageId in confirmedGone }.toSet()
                        mutateJob(immediate = true) { job ->
                            val nextItems = job.items.toMutableList()
                            for (idx in confirmedIndexSet) {
                                nextItems[idx] = nextItems[idx].copy(state = MoveCopyItemState.DONE)
                            }
                            job.copy(items = nextItems)
                        }
                    }
                }
                totalConfirmedDeleted
            }
        }

        private suspend fun confirmSourceDeleteChunk(srcChatId: Long, ids: List<Long>): Set<Long> {
            for (delTry in 0 until 3) {
                reserveAndWaitControlRpc(weightItems = 1)
                val answer = withTimeoutOrNull(DELETE_ANSWER_TIMEOUT_MS) {
                    sendForAccount(slot, TdApi.DeleteMessages(srcChatId, ids.toLongArray(), true))
                }
                when (answer) {
                    is TdApi.Ok -> return ids.toHashSet()
                    is TdApi.Error -> {
                        if (com.awd.teledrive.core.TdErrors.isPeerFlood(answer.message)) {
                            handlePeerFlood()
                        }
                        val retrySec = com.awd.teledrive.core.TdErrors.retryAfterSec(answer.code, answer.message)
                        if (retrySec != null) {
                            handleFloodSignal(retrySec, "move_delete_429")
                            continue
                        }
                        Log.w("DriveRepo", "Move source delete not confirmed by Telegram: ${answer.code} ${answer.message}")
                        return emptySet()
                    }
                    else -> {
                        Log.w("DriveRepo", "Move source delete timed out for $srcChatId (${ids.size} items)")
                        return emptySet()
                    }
                }
            }
            return emptySet()
        }

        private fun pruneDeletedSourceManifestKeys(srcChatId: Long, slotSavedChatId: Long, confirmedGone: Set<Long>) {
            if (!isSameAccount()) return
            val oldMetaIds = ArrayList<Long>()
            synchronized(manifestLock) {
                if (isSameAccount()) {
                    val cur = currentManifest
                    val updatedMappings = cur.fileMappings.toMutableMap()
                    val updatedMetaIds = cur.fileMetadataIds.toMutableMap()
                    val updatedMarks = currentItems(cur).toMutableMap()
                    var marksPruned = false
                    for (id in confirmedGone) {
                        if (updatedMarks.remove(fileMarkKey(srcChatId, id)) != null) {
                            marksPruned = true
                        }
                        if (srcChatId == slotSavedChatId && slotSavedChatId != 0L) {
                            updatedMappings.remove(id.toString())
                            updatedMetaIds.remove(id.toString())?.takeIf { it != 0L }?.let { oldMetaIds.add(it) }
                        }
                    }
                    val mappingsChanged = updatedMappings.size != cur.fileMappings.size || updatedMetaIds.size != cur.fileMetadataIds.size
                    if (marksPruned || mappingsChanged) {
                        val compacted = if (marksPruned) ItemMarksLogic.compact(updatedMarks) else cur.items
                        currentManifest = cur.copy(
                            items = compacted,
                            trashedFileIds = if (marksPruned) ItemMarksLogic.trashedFiles(compacted) else cur.trashedFileIds,
                            trashedFolderIds = if (marksPruned) ItemMarksLogic.trashedFolders(compacted) else cur.trashedFolderIds,
                            fileMappings = updatedMappings,
                            fileMetadataIds = updatedMetaIds,
                            updatedAt = System.currentTimeMillis() / 1000
                        )
                        manifestDirty.set(true)
                        scheduleSaveLocalManifest()
                    }
                }
            }
            if (oldMetaIds.isNotEmpty() && slotSavedChatId != 0L) {
                oldMetaIds.chunked(100).forEach { metaChunk ->
                    telegramClient.sendToSlot(slot, TdApi.DeleteMessages(slotSavedChatId, metaChunk.toLongArray(), true)) {}
                }
            }
        }

        private suspend fun reconcileAwaitingDeleteOnResume() {
            if (currentJob.isCopy) return
            val awaitingPairs = currentJob.items.indices
                .filter { currentJob.items[it].state == MoveCopyItemState.COPIED_AWAITING_DELETE }
                .map { idx -> idx to currentJob.items[idx].destMessageId }
            if (awaitingPairs.isEmpty()) return

            val liveDestIds = HashSet<Long>()
            val toQuery = awaitingPairs.mapNotNull { it.second?.takeIf { id -> id > 0L } }.distinct()
            for (chunk in toQuery.chunked(50)) {
                awaitNetworkAndFloodGate(currentJob.destChatId, currentJob.destChatId)
                val result = withTimeoutOrNull(30_000L) {
                    sendForAccount(slot, TdApi.GetMessages(currentJob.destChatId, chunk.toLongArray()))
                } as? TdApi.Messages
                result?.messages.orEmpty().filterNotNull()
                    .filter { it.chatId == currentJob.destChatId && it.sendingState == null }
                    .forEach { liveDestIds.add(it.id) }
            }
            val reconciliation = MoveCopyEngine.reconcileAwaitingDelete(awaitingPairs, liveDestIds)
            if (reconciliation.missingDestToRecopyIndices.isNotEmpty()) {
                Log.w("DriveRepo", "Resume reconciliation: ${reconciliation.missingDestToRecopyIndices.size} missing destination copies reset to PENDING for safe re-copy")
                mutateJob(immediate = true) { job ->
                    val nextItems = job.items.toMutableList()
                    for (idx in reconciliation.missingDestToRecopyIndices) {
                        nextItems[idx] = nextItems[idx].copy(
                            state = MoveCopyItemState.PENDING,
                            destMessageId = null,
                            sentAtMs = 0L
                        )
                    }
                    job.copy(items = nextItems)
                }
            }
            if (reconciliation.readyToDeleteIndices.isNotEmpty()) {
                flushConfirmedSourceDeletes(minBatchSize = 1)
            }
        }

        private suspend fun persistConfirmedCrossChatBatch(records: List<ConfirmedCopyRecord>) {
            val validRecords = records.filter {
                it.finalMsg.chatId == currentJob.destChatId && it.finalMsg.sendingState == null && it.finalMsg.id > 0L
            }
            if (validRecords.isEmpty()) return
            val destChatId = currentJob.destChatId
            CrashLog.record("move stage=persist confirmed=${validRecords.size}")
            val slotSavedChatId = savedMessagesChatId
            val destIsSavedMessages = destChatId == slotSavedChatId && slotSavedChatId != 0L
            val nowMs = System.currentTimeMillis()
            val slotPrefsName = if (slot == "default") "teledrive_manifest_store" else "teledrive_manifest_store_$slot"
            val editor = context.getSharedPreferences(slotPrefsName, Context.MODE_PRIVATE).edit()
            val tempIdsToDelete = ArrayList<Long>()
            val entitiesToInsert = ArrayList<DriveItemEntity>(validRecords.size)

            var prefsDirty = false
            for (rec in validRecords) {
                val msg = rec.finalMsg
                val item = rec.item
                val cleanDestVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
                recentlyCreatedMessageIds[destChatId to msg.id] = nowMs
                val destCaption = extractTdCaption(msg)
                val captionName = SplitCaption.stripMetadataTags(destCaption)
                if (item.fileName.isNotBlank() && item.fileName != captionName) {
                    editor.putString("file_rename_${destChatId}_${msg.id}", item.fileName)
                    if (destIsSavedMessages) editor.putString("file_rename_0_${msg.id}", item.fileName)
                    prefsDirty = true
                }
                if (cleanDestVf != "0") {
                    editor.putString("file_vf_${destChatId}_${msg.id}", cleanDestVf)
                    if (destIsSavedMessages) editor.putString("file_vf_0_${msg.id}", cleanDestVf)
                    prefsDirty = true
                }
                if (item.originalTimestamp > 0L && !destCaption.contains("[OTIME:${item.originalTimestamp}]")) {
                    editor.putLong("file_otime_${destChatId}_${msg.id}", item.originalTimestamp)
                    if (destIsSavedMessages) editor.putLong("file_otime_0_${msg.id}", item.originalTimestamp)
                    prefsDirty = true
                }
                if (rec.tempMsgIdToReplace != null && rec.tempMsgIdToReplace != msg.id) {
                    tempIdsToDelete.add(rec.tempMsgIdToReplace)
                }
            }
            if (prefsDirty) editor.apply()

            val keptStarIndices = updateManifestForConfirmedCrossChat(validRecords, destChatId, destIsSavedMessages, nowMs)

            if (tempIdsToDelete.isNotEmpty()) {
                slotDao.deleteItemsByIdsInChat(destChatId, tempIdsToDelete)
            }
            for (rec in validRecords) {
                val msg = rec.finalMsg
                val item = rec.item
                val cleanDestVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
                val keepStar = rec.idx in keptStarIndices
                val finalEntity = mapMessageToEntity(destChatId, msg)?.copy(
                    name = item.fileName,
                    virtualParentId = cleanDestVf,
                    isEncrypted = item.isEncrypted,
                    createdAt = if (item.originalTimestamp > 0L) item.originalTimestamp else msg.date.toLong() * 1000L,
                    thumbnailPath = item.thumbnailPath,
                    localPath = item.localPath
                )
                if (finalEntity != null) {
                    entitiesToInsert.add(if (keepStar) finalEntity.copy(isStarred = true) else finalEntity)
                }
            }
            if (entitiesToInsert.isNotEmpty()) {
                slotDao.insertItemsPreservingStarred(entitiesToInsert)
            }

            val nextState = MoveCopyQueuePlanner.nextStateAfterCopyConfirmed(currentJob.isCopy)
            mutateJob(immediate = false) { job ->
                val nextItems = job.items.toMutableList()
                for (rec in validRecords) {
                    nextItems[rec.idx] = nextItems[rec.idx].copy(
                        state = nextState,
                        destMessageId = rec.finalMsg.id
                    )
                }
                job.copy(items = nextItems)
            }
        }

        private fun updateManifestForConfirmedCrossChat(
            validRecords: List<ConfirmedCopyRecord>,
            destChatId: Long,
            destIsSavedMessages: Boolean,
            nowMs: Long
        ): HashSet<Int> {
            val keptStarIndices = HashSet<Int>()
            if (!isSameAccount()) return keptStarIndices
            synchronized(manifestLock) {
                if (!isSameAccount()) return@synchronized
                val cur = currentManifest
                val updatedMappings = if (destIsSavedMessages) cur.fileMappings.toMutableMap() else null
                val updatedMarks = currentItems(cur).toMutableMap()
                var marksChanged = false
                var mappingsChanged = false

                for (rec in validRecords) {
                    val msg = rec.finalMsg
                    val item = rec.item
                    val cleanDestVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
                    val destCaptionTag = parseVirtualFolderTag(extractTdCaption(msg)) ?: "0"
                    if (updatedMappings != null) {
                        if (rec.tempMsgIdToReplace != null && rec.tempMsgIdToReplace != msg.id) {
                            updatedMappings.remove(rec.tempMsgIdToReplace.toString())
                        }
                        updatedMappings[msg.id.toString()] = cleanDestVf
                        mappingsChanged = true
                    }
                    val destKey = fileMarkKey(destChatId, msg.id)
                    if (cleanDestVf != "0" || destCaptionTag != cleanDestVf) {
                        updatedMarks[destKey] = ItemMarksLogic.placed(updatedMarks[destKey], cleanDestVf, nowMs)
                        marksChanged = true
                    }
                    val keepStar = !currentJob.isCopy && (
                        item.isStarred ||
                            ItemMarksLogic.isStarred(updatedMarks[fileMarkKey(item.sourceChatId, item.sourceMessageId)])
                        )
                    if (keepStar) {
                        keptStarIndices.add(rec.idx)
                        updatedMarks[destKey] = ItemMarksLogic.starred(updatedMarks[destKey], true, nowMs)
                        marksChanged = true
                    }
                }

                if (marksChanged || mappingsChanged) {
                    val compactedMarks = if (marksChanged) ItemMarksLogic.compact(updatedMarks) else cur.items
                    currentManifest = cur.copy(
                        stateVersion = if (marksChanged) 2 else cur.stateVersion,
                        items = compactedMarks,
                        trashedFileIds = if (marksChanged) ItemMarksLogic.trashedFiles(compactedMarks) else cur.trashedFileIds,
                        trashedFolderIds = if (marksChanged) ItemMarksLogic.trashedFolders(compactedMarks) else cur.trashedFolderIds,
                        fileMappings = updatedMappings ?: cur.fileMappings,
                        updatedAt = maxOf(cur.updatedAt, System.currentTimeMillis() / 1000)
                    )
                    manifestDirty.set(true)
                    scheduleSaveLocalManifest()
                }
            }
            return keptStarIndices
        }

        private suspend fun processSplitGroupItems() {
            val splitIndices = currentJob.items.indices.filter { idx ->
                MoveCopyQueuePlanner.classifyItem(currentJob.items[idx], currentJob.isCopy, currentJob.destChatId) ==
                    MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE_SPLIT
            }
            for (idx in splitIndices) {
                if (isCancelled() || !isSameAccount()) break
                processSplitGroupItem(idx)
            }
        }

        private suspend fun processSplitGroupItem(idx: Int) {
            val item = currentJob.items[idx]
            val groupId = item.splitGroupId
            if (groupId.isNullOrBlank()) {
                skipItemWithReason(idx, MoveCopyErrorKind.UNSUPPORTED_SPLIT, "Split group ID missing (source kept safe)", immediate = true)
                return
            }
            currentFileNameRef.set(item.fileName)
            val dbParts = slotDao.getSplitPartsByGroupsInChatSync(item.sourceChatId, listOf(groupId))
            val resolved = splitMessageIds(slot, item.sourceChatId, groupId, dbParts)
            val expectedParts = maxOf(item.totalParts, dbParts.maxOfOrNull { it.totalParts } ?: 1)
            if (resolved == null || resolved.second.size < expectedParts) {
                if (isSameAccount()) skippedSplits.update { old -> old + item.fileName }
                skipItemWithReason(
                    idx,
                    MoveCopyErrorKind.UNSUPPORTED_SPLIT,
                    "Split file incomplete (${resolved?.second?.size ?: 0}/$expectedParts parts found); source kept intact",
                    immediate = true
                )
                return
            }

            val partIds = resolved.second.sorted()
            val newGroupId = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
            val cleanDestVf = currentJob.effectiveDestVirtualIdFor(item).ifBlank { "0" }
            val copiedDestMsgs = ArrayList<TdApi.Message>(partIds.size)
            var splitFailedReason: String? = null

            for ((partIdx, srcPartId) in partIds.withIndex()) {
                if (isCancelled() || !isSameAccount()) { splitFailedReason = "Cancelled"; break }
                reserveAndWaitForSend(1)
                val srcPartMsg = withTimeoutOrNull(30_000L) {
                    sendForAccount(slot, TdApi.GetMessage(item.sourceChatId, srcPartId))
                } as? TdApi.Message
                if (srcPartMsg == null) {
                    splitFailedReason = "Could not load split part ${partIdx + 1}/$expectedParts"
                    break
                }
                val oldCap = extractTdCaption(srcPartMsg)
                val updatedCap = MoveCopyEngine.fitCaptionPreservingMarkers(
                    oldCap.replace("ID:$groupId|", "ID:$newGroupId|").let { c ->
                        if (cleanDestVf != "0" && !c.contains("[VF:")) "$c [VF:$cleanDestVf]" else c
                    }
                )
                val inputContent = buildCrossChatInputContent(srcPartMsg.content, TdApi.FormattedText(updatedCap, emptyArray()))
                if (inputContent == null) {
                    splitFailedReason = "Unsupported split part content"
                    break
                }
                val sendMeta = PendingSendMeta(
                    fileName = item.fileName,
                    virtualFolderId = cleanDestVf,
                    isEncrypted = item.isEncrypted,
                    thumbnailPath = item.thumbnailPath,
                    localPath = item.localPath,
                    handledByCaller = true,
                    originalTimestamp = item.originalTimestamp
                )
                val partDispatchStartMs = System.currentTimeMillis()
                val sendRes = telegramSendGate.withSendPermit(slot, jobCtx) {
                    withSlowPacingIndicator {
                        withTimeoutOrNull(60_000L) {
                            sendCrossChatAndRegisterMeta(
                                slot = slot,
                                destChatId = currentJob.destChatId,
                                request = TdApi.SendMessage(currentJob.destChatId, null, null, null, null, inputContent),
                                sendMeta = sendMeta
                            )
                        }
                    }
                }
                val sentPart = when (sendRes) {
                    is TdApi.Message -> confirmSentMessage(currentJob.destChatId, sendRes, 90_000L, slot)
                    is TdApi.Error -> {
                        val cls = MoveCopyEngine.classifyTdError(sendRes.code, sendRes.message)
                        if (cls.kind == MoveCopyErrorKind.PEER_FLOOD) handlePeerFlood()
                        if (cls.kind == MoveCopyErrorKind.FLOOD_WAIT && cls.retryAfterSec != null) {
                            handleFloodSignal(cls.retryAfterSec, "split_send_429")
                        }
                        splitFailedReason = cls.userReason
                        null
                    }
                    else -> { splitFailedReason = "Timeout sending split part ${partIdx + 1}/$expectedParts"; null }
                }
                if (sentPart == null || sentPart.sendingState != null) {
                    if (splitFailedReason == null) splitFailedReason = "Split part ${partIdx + 1}/$expectedParts was not confirmed"
                    break
                }
                telegramSendGate.recordConfirmedItem(slot, jobCtx, System.currentTimeMillis() - partDispatchStartMs, 1)
                copiedDestMsgs.add(sentPart)
            }

            if (splitFailedReason != null || copiedDestMsgs.size != partIds.size) {
                if (copiedDestMsgs.isNotEmpty()) {
                    deleteMessagesConfirmed(slot, currentJob.destChatId, copiedDestMsgs.map { it.id })
                }
                skipItemWithReason(
                    idx,
                    MoveCopyErrorKind.UNSUPPORTED_SPLIT,
                    splitFailedReason ?: "Split transfer failed (source kept safe)",
                    immediate = true
                )
                return
            }

            val newPartIds = copiedDestMsgs.map { it.id }
            val newEntities = copiedDestMsgs.mapIndexedNotNull { pIdx, m ->
                mapMessageToEntity(currentJob.destChatId, m)?.copy(
                    name = item.fileName,
                    virtualParentId = cleanDestVf,
                    isEncrypted = item.isEncrypted,
                    splitGroupId = newGroupId,
                    partIndex = pIdx,
                    totalParts = newPartIds.size
                )
            }
            if (newEntities.isNotEmpty()) slotDao.insertItemsPreservingStarred(newEntities)
            if (isSameAccount()) {
                synchronized(manifestLock) {
                    val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
                    val oldMaster = updatedMasters[groupId]
                    updatedMasters[newGroupId] = SplitFileMaster(
                        groupId = newGroupId,
                        originalName = item.fileName,
                        totalSize = oldMaster?.totalSize ?: item.size,
                        mimeType = item.mimeType,
                        totalParts = newPartIds.size,
                        virtualFolderId = cleanDestVf,
                        isEncrypted = item.isEncrypted,
                        partMessageIds = newPartIds,
                        originalTimestamp = item.originalTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        chatId = currentJob.destChatId
                    )
                    currentManifest = currentManifest.copy(splitFileMasters = updatedMasters, updatedAt = System.currentTimeMillis() / 1000)
                    manifestDirty.set(true)
                    saveLocalManifest()
                }
            }
            if (!currentJob.isCopy) {
                val deletedSrc = deleteSplitMessages(slot, item.sourceChatId, resolved.first, partIds)
                if (deletedSrc) {
                    slotDao.deleteItemsByIdsInChat(item.sourceChatId, partIds)
                    synchronized(manifestLock) {
                        val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
                        updatedMasters.remove(groupId)
                        currentManifest = currentManifest.copy(splitFileMasters = updatedMasters)
                        manifestDirty.set(true)
                        saveLocalManifest()
                    }
                }
            }
            updateItemAt(idx, immediate = true) {
                it.copy(state = MoveCopyItemState.DONE, destMessageId = newPartIds.firstOrNull())
            }
        }

        private suspend fun processCrossChatPipeline() {
            val copyOrMoveIndices = currentJob.items.indices.filter { idx ->
                MoveCopyQueuePlanner.classifyItem(currentJob.items[idx], currentJob.isCopy, currentJob.destChatId) ==
                    MoveCopyQueuePlanner.ResumeAction.COPY_OR_MOVE
            }
            if (copyOrMoveIndices.isEmpty()) return

            val destIsChannel = involvesChannel && chats[currentJob.destChatId]?.type !is TdApi.ChatTypePrivate
            val sourceIsChannel = sourceIds.any { it != savedMessagesChatId && chats[it]?.type !is TdApi.ChatTypePrivate }
            val profile = MoveCopyQueuePlanner.profile(sourceIsChannel, destIsChannel, currentJob.totalResumeCount > 0)
            CrashLog.record("move stage=plan sourceChannel=$sourceIsChannel destChannel=$destIsChannel batch=${profile.batchSize} workers=${profile.workers} cap=${confirmCap.maxCap}")
            val fwdOptions = TdApi.MessageSendOptions()
            val windows = copyOrMoveIndices.chunked(profile.window)

            coroutineScope {
                var prefetchedDeferred = async { prefetchMessages(windows.first()) }
                try {
                    for (winIdx in windows.indices) {
                        if (isCancelled() || !isSameAccount()) break
                        val windowIndices = windows[winIdx]
                        val windowStartMs = System.currentTimeMillis()
                        activeWindowStartMs = windowStartMs
                        CrashLog.record("move stage=prefetch size=${windowIndices.size}")
                        val prefetchedWindow = prefetchedDeferred.await()
                        // Overlap prefetch of the next window while the current window dispatches/confirms (S5).
                        if (winIdx + 1 < windows.size && !isCancelled() && isSameAccount()) {
                            val nextWindow = windows[winIdx + 1]
                            prefetchedDeferred = async { prefetchMessages(nextWindow) }
                        }

                        val batchCandidates = windowIndices.map { idx ->
                            val item = currentJob.items[idx]
                            val srcMsg = prefetchedWindow[item.sourceChatId to item.sourceMessageId]
                            val isProtected = chats[item.sourceChatId]?.hasProtectedContent == true
                            val albumId = srcMsg?.mediaAlbumId ?: item.mediaAlbumId
                            val existingCap = srcMsg?.let { extractTdCaption(it) }.orEmpty()
                            // Q2 strict eligibility preserved unchanged.
                            val canBatch = if (srcMsg != null && item.sentAtMs == 0L && !isProtected) {
                                MoveCopyQueuePlanner.canFastBatchForwardCaption(
                                    existingCaption = existingCap,
                                    fileName = item.fileName,
                                    isEncrypted = item.isEncrypted
                                )
                            } else false
                            val ineligReason = if (canBatch) null else when {
                                srcMsg == null -> "missing_msg"
                                item.sentAtMs > 0L -> "pending_resume"
                                isProtected -> "protected"
                                item.isEncrypted -> "encrypted"
                                existingCap.length > 900 -> "caption_too_long"
                                else -> "caption_mismatch"
                            }
                            diagTracker.recordEligibility(canBatch, ineligReason)
                            MoveCopyQueuePlanner.CrossChatBatchCandidate(
                                index = idx,
                                sourceChatId = item.sourceChatId,
                                canBatchForward = canBatch,
                                hasPendingSentAt = item.sentAtMs > 0L,
                                mediaAlbumId = albumId
                            )
                        }
                        val (gateBatchCap, gateConcCap) = telegramSendGate.currentPlanLimits(
                            slot = slot,
                            destChatId = currentJob.destChatId,
                            jobCtx = jobCtx
                        )
                        val adaptiveBatchCap = gateBatchCap.coerceAtMost(jobCtx.tier.maxBatchSize)
                        val plannedUnits = MoveCopyQueuePlanner.planCrossChatBatches(
                            candidates = batchCandidates,
                            maxBatchSize = adaptiveBatchCap
                        )
                        val hasBatchUnits = plannedUnits.any {
                            it is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward ||
                                it is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward
                        }
                        if (hasBatchUnits) {
                            diagTracker.recordBatchPlan(
                                maxBatchSize = adaptiveBatchCap,
                                totalWindows = 1,
                                confirmParallelism = gateConcCap
                            )
                        }
                        val plannedSingleCount = plannedUnits.count { it is MoveCopyQueuePlanner.CrossChatWorkUnit.SingleItem }
                        val singleWorkerCount = MoveCopyEngine.workerCountFor(
                            itemSizes = windowIndices.map { currentJob.items[it].size },
                            sourceIsChannel = sourceIsChannel,
                            destIsChannel = destIsChannel,
                            resumed = currentJob.totalResumeCount > 0 || jobCtx.floodCountInJob > 0
                        ).coerceAtMost(gateConcCap)
                        if (plannedSingleCount > 0) {
                            diagTracker.recordSingleWorkers(
                                planned = singleWorkerCount,
                                actual = minOf(singleWorkerCount, plannedSingleCount)
                            )
                        }

                        MoveCopyPipeline.runWindow(
                            plannedUnits = plannedUnits,
                            confirmCap = confirmCap,
                            singleWorkerCount = singleWorkerCount,
                            isStopped = { isCancelled() || !isSameAccount() },
                            dispatchBatchUnit = { unit -> dispatchBatchOrAlbumUnit(unit, fwdOptions) },
                            confirmBatchItem = { srcChatId, idx, tempMsg ->
                                confirmSingleBatchForwardItem(idx, tempMsg, srcChatId)
                            },
                            onUnitConfirmed = { srcChatId, indices, tempMessages, results ->
                                finalizeConfirmedBatchUnit(srcChatId, indices, tempMessages, results)
                            },
                            processSingleItem = { idx ->
                                processSingleCrossChatItemSafe(idx, prefetchedWindow, fwdOptions)
                            },
                            onItemConfirmed = { _, idx, _, res ->
                                if (res?.second != null) {
                                    val started = itemDispatchStartMs.remove(idx) ?: System.currentTimeMillis()
                                    val latency = (System.currentTimeMillis() - started).coerceAtLeast(50L)
                                    onSmoothItemConfirmed(idx, latency)
                                }
                            },
                            maxInFlightUnits = gateConcCap
                        )

                        flushJournalNow()
                        activeWindowStartMs = 0L
                        diagTracker.recordWindowBarrierWait(System.currentTimeMillis() - windowStartMs)
                    }
                } finally {
                    prefetchedDeferred.cancel()
                }
            }
        }

        private suspend fun dispatchBatchOrAlbumUnit(
            unit: MoveCopyQueuePlanner.CrossChatWorkUnit,
            fwdOptions: TdApi.MessageSendOptions
        ): MoveCopyPipeline.DispatchedUnit<TdApi.Message>? {
            val unitSourceChatId = when (unit) {
                is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> unit.sourceChatId
                is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> unit.sourceChatId
                else -> return null
            }
            val unitIndices = when (unit) {
                is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward -> unit.indices
                is MoveCopyQueuePlanner.CrossChatWorkUnit.BatchForward -> unit.indices
                else -> return null
            }
            val isAlbumUnit = unit is MoveCopyQueuePlanner.CrossChatWorkUnit.AlbumForward
            val fallbackSingles = ArrayList<Int>()
            var batchFloodRetries = 0

            while (batchFloodRetries < TelegramSendGate.MAX_AUTO_FLOOD_RESUMES_PER_JOB) {
                try {
                    val activeIndices = unitIndices.filter { currentJob.items[it].state == MoveCopyItemState.PENDING }
                    if (activeIndices.isEmpty()) {
                        return if (fallbackSingles.isEmpty()) null else MoveCopyPipeline.DispatchedUnit(
                            sourceChatId = unitSourceChatId,
                            indices = emptyList(),
                            tempMessages = emptyList(),
                            fallbackSingleIndices = fallbackSingles
                        )
                    }

                    currentFileNameRef.set(currentJob.items[activeIndices.first()].fileName)
                    val chunkPlan = MoveCopyQueuePlanner.prepareForwardChunk(activeIndices) { idx ->
                        currentJob.items[idx].sourceMessageId
                    }
                    if (chunkPlan.overflowSingleIndices.isNotEmpty()) {
                        fallbackSingles.addAll(chunkPlan.overflowSingleIndices)
                    }
                    val sortedIndices = chunkPlan.sortedIndices
                    if (sortedIndices.isEmpty()) {
                        return if (fallbackSingles.isEmpty()) null else MoveCopyPipeline.DispatchedUnit(
                            sourceChatId = unitSourceChatId,
                            indices = emptyList(),
                            tempMessages = emptyList(),
                            fallbackSingleIndices = fallbackSingles
                        )
                    }

                    // Dual-check gate + per-item token bucket reservation (sleeps outside send permit).
                    reserveAndWaitForSend(sortedIndices.size)

                    val sendMetas = sortedIndices.map { idx ->
                        val item = currentJob.items[idx]
                        PendingSendMeta(
                            fileName = item.fileName,
                            virtualFolderId = currentJob.effectiveDestVirtualIdFor(item),
                            isEncrypted = item.isEncrypted,
                            thumbnailPath = item.thumbnailPath,
                            localPath = item.localPath,
                            handledByCaller = true,
                            originalTimestamp = item.originalTimestamp
                        )
                    }
                    val sentNowMs = System.currentTimeMillis()
                    for (idx in sortedIndices) itemDispatchStartMs[idx] = sentNowMs
                    mutateJob(immediate = false) { job ->
                        val nextItems = job.items.toMutableList()
                        for (idx in sortedIndices) nextItems[idx] = nextItems[idx].copy(sentAtMs = sentNowMs)
                        job.copy(items = nextItems)
                    }
                    val fwdRes = telegramSendGate.withSendPermit(slot, jobCtx) {
                        withSlowPacingIndicator {
                            withTimeoutOrNull(45_000L) {
                                sendCrossChatBatchAndRegisterMeta(
                                    slot = slot,
                                    destChatId = currentJob.destChatId,
                                    request = TdApi.ForwardMessages(
                                        currentJob.destChatId,
                                        null,
                                        unitSourceChatId,
                                        chunkPlan.sortedMessageIds,
                                        fwdOptions,
                                        true,
                                        false
                                    ),
                                    sendMetaByIndex = sendMetas
                                )
                            }
                        }
                    }
                    when (fwdRes) {
                        is TdApi.Messages -> {
                            val returned = fwdRes.messages
                            if (!MoveCopyQueuePlanner.alignedReply(sortedIndices.size, returned?.size)) {
                                if (returned.isNullOrEmpty()) {
                                    mutateJob(immediate = false) { job ->
                                        val nextItems = job.items.toMutableList()
                                        for (idx in sortedIndices) nextItems[idx] = nextItems[idx].copy(sentAtMs = 0L)
                                        job.copy(items = nextItems)
                                    }
                                }
                                fallbackSingles.addAll(sortedIndices)
                                return MoveCopyPipeline.DispatchedUnit(
                                    sourceChatId = unitSourceChatId,
                                    indices = emptyList(),
                                    tempMessages = emptyList(),
                                    fallbackSingleIndices = fallbackSingles
                                )
                            }
                            return MoveCopyPipeline.DispatchedUnit(
                                sourceChatId = unitSourceChatId,
                                indices = sortedIndices,
                                tempMessages = returned!!.toList(),
                                fallbackSingleIndices = fallbackSingles
                            )
                        }
                        is TdApi.Error -> {
                            val classified = MoveCopyEngine.classifyTdError(fwdRes.code, fwdRes.message)
                            mutateJob(immediate = false) { job ->
                                val nextItems = job.items.toMutableList()
                                for (idx in sortedIndices) nextItems[idx] = nextItems[idx].copy(sentAtMs = 0L)
                                job.copy(items = nextItems)
                            }
                            if (classified.kind == MoveCopyErrorKind.PEER_FLOOD) {
                                handlePeerFlood()
                            } else if (classified.kind == MoveCopyErrorKind.FLOOD_WAIT && classified.retryAfterSec != null) {
                                handleFloodSignal(classified.retryAfterSec, "batch_fwd_429")
                                batchFloodRetries++
                            } else if (classified.kind == MoveCopyErrorKind.PROTECTED_CONTENT || classified.kind == MoveCopyErrorKind.PERMISSION_DENIED) {
                                diagTracker.recordError(classified.kind.name, fwdRes.code)
                                for (idx in sortedIndices) {
                                    skipItemWithReason(idx, classified.kind, classified.userReason, immediate = false)
                                }
                                return null
                            } else {
                                Log.w("DriveRepo", "${if (isAlbumUnit) "Album" else "Batch"} ForwardMessages returned ${fwdRes.code} ${fwdRes.message}; falling back to single-item")
                                fallbackSingles.addAll(sortedIndices)
                                return MoveCopyPipeline.DispatchedUnit(
                                    sourceChatId = unitSourceChatId,
                                    indices = emptyList(),
                                    tempMessages = emptyList(),
                                    fallbackSingleIndices = fallbackSingles
                                )
                            }
                        }
                        else -> {
                            fallbackSingles.addAll(sortedIndices)
                            return MoveCopyPipeline.DispatchedUnit(
                                sourceChatId = unitSourceChatId,
                                indices = emptyList(),
                                tempMessages = emptyList(),
                                fallbackSingleIndices = fallbackSingles
                            )
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (paused: JobPausedByGateException) {
                    throw paused
                } catch (t: Throwable) {
                    Log.w("DriveRepo", "Batch forward error for $jobId, falling back to single-item: ${t.message}", t)
                    fallbackSingles.addAll(unitIndices.filter { currentJob.items[it].state == MoveCopyItemState.PENDING })
                    return MoveCopyPipeline.DispatchedUnit(
                        sourceChatId = unitSourceChatId,
                        indices = emptyList(),
                        tempMessages = emptyList(),
                        fallbackSingleIndices = fallbackSingles
                    )
                }
            }
            // Never fan out to N singles after hitting max flood retries!
            val remSec = telegramSendGate.activeWaitStatus(slot)?.remainingSec ?: 60
            throw JobPausedByGateException(
                "Paused after repeated Telegram rate limits (wait ${TelegramSendGate.formatWaitCountdown(remSec)}).",
                telegramSendGate.floodUntilMs(slot)
            )
        }

        private suspend fun finalizeConfirmedBatchUnit(
            unitSourceChatId: Long,
            sortedIndices: List<Int>,
            tempMessages: List<TdApi.Message?>,
            confirmResults: List<Triple<Int, TdApi.Message?, Boolean>?>
        ): List<Int> {
            val confirmedRecords = ArrayList<ConfirmedCopyRecord>(sortedIndices.size)
            val resetSentAtIndices = ArrayList<Int>()
            val fallbackSingles = ArrayList<Int>()

            for (pos in sortedIndices.indices) {
                val idx = sortedIndices[pos]
                val res = confirmResults.getOrNull(pos)
                val confirmedMsg = res?.second
                val timedOut = res?.third ?: false
                val tempId = tempMessages.getOrNull(pos)?.id
                if (confirmedMsg != null) {
                    confirmedRecords.add(ConfirmedCopyRecord(idx, currentJob.items[idx], confirmedMsg, tempId))
                } else if (!isCancelled() && isSameAccount()) {
                    if (!timedOut) resetSentAtIndices.add(idx)
                    fallbackSingles.add(idx)
                }
            }
            if (resetSentAtIndices.isNotEmpty()) {
                mutateJob(immediate = false) { job ->
                    val nextItems = job.items.toMutableList()
                    for (idx in resetSentAtIndices) nextItems[idx] = nextItems[idx].copy(sentAtMs = 0L)
                    job.copy(items = nextItems)
                }
            }
            if (confirmedRecords.isNotEmpty()) {
                persistConfirmedCrossChatBatch(confirmedRecords)
                repeat(confirmedRecords.size) { confirmCap.recordSuccess() }
            }
            if (!currentJob.isCopy && confirmedRecords.isNotEmpty()) {
                flushConfirmedSourceDeletes(minBatchSize = 20)
            }
            return fallbackSingles
        }

        private suspend fun confirmSingleBatchForwardItem(
            idx: Int,
            tempMsg: TdApi.Message?,
            unitSourceChatId: Long
        ): Triple<Int, TdApi.Message?, Boolean> {
            if (tempMsg == null) return Triple(idx, null, false)
            if (tempMsg.chatId != currentJob.destChatId) return Triple(idx, null, true)
            currentFileNameRef.set(currentJob.items[idx].fileName)
            val tempId = tempMsg.id
            var timedOut = false
            var failErr: TdApi.Error? = null
            val confirmed: TdApi.Message? = if (tempMsg.sendingState == null) {
                tempMsg
            } else {
                val key = SendKey(slot, currentJob.destChatId, tempId)
                val sendDeferred = pendingMessageSends.getOrPut(key) { kotlinx.coroutines.CompletableDeferred() }
                val alreadyDone = completedMessageSends.remove(key)
                if (alreadyDone != null) {
                    alreadyDone
                } else if (failedMessageSends.remove(key) == true) {
                    failErr = failedSendErrors.remove(key)
                    null
                } else {
                    val outcome = withTimeoutOrNull(60_000L) {
                        awaitSendOutcome(
                            chatId = currentJob.destChatId,
                            temporaryId = tempId,
                            deferred = sendDeferred,
                            slot = slot,
                            pollIntervalMs = 4_000L,
                            skipFolderRefreshOnMiss = true,
                            onSlowWait = { setSlowWait(it) }
                        )
                    }
                    when (outcome) {
                        is SendOutcome.Sent -> outcome.message
                        is SendOutcome.Failed -> { failErr = outcome.error; null }
                        null -> {
                            val probed = withTimeoutOrNull(10_000L) {
                                sendForAccount(slot, TdApi.GetMessage(currentJob.destChatId, tempId))
                            } as? TdApi.Message
                            if (probed != null && probed.chatId == currentJob.destChatId && probed.sendingState == null) {
                                probed
                            } else {
                                timedOut = true
                                completedMessageSends.remove(key)
                                null
                            }
                        }
                        else -> null
                    }
                }
            }

            if (confirmed != null && confirmed.sendingState == null) {
                return Triple(idx, confirmed, false)
            }
            if (!timedOut) {
                val key = SendKey(slot, currentJob.destChatId, tempId)
                pendingMessageSends.remove(key)
                pendingSendMetaMap.remove(key)
                slotDao.deleteItemCompletely(tempId, currentJob.destChatId)
                telegramClient.sendToSlot(slot, TdApi.DeleteMessages(currentJob.destChatId, longArrayOf(tempId), true)) {}
            }
            if (failErr != null && com.awd.teledrive.core.TdErrors.isPeerFlood(failErr.message)) {
                handlePeerFlood()
            }
            val retrySec = failErr?.let { com.awd.teledrive.core.TdErrors.retryAfterSec(it.code, it.message) }
            if (retrySec != null) {
                handleFloodSignal(retrySec, "batch_confirm_429")
            } else if (timedOut) {
                diagTracker.recordError("SEND_TIMEOUT", isTimeout = true)
            }
            return Triple(idx, null, timedOut)
        }

        private suspend fun processSingleCrossChatItemSafe(
            idx: Int,
            prefetchedWindow: Map<Pair<Long, Long>, TdApi.Message>,
            fwdOptions: TdApi.MessageSendOptions
        ) {
            if (currentJob.items[idx].state != MoveCopyItemState.PENDING) return
            try {
                processSingleCrossChatItem(idx, prefetchedWindow, fwdOptions)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (paused: JobPausedByGateException) {
                throw paused
            } catch (t: Throwable) {
                Log.e("DriveRepo", "Cross-chat Move/Copy failed for item index $idx in $jobId: ${t.message}", t)
                runCatching {
                    skipItemWithReason(
                        idx,
                        MoveCopyErrorKind.UNKNOWN,
                        t.message?.takeIf { it.isNotBlank() }?.take(120) ?: t.javaClass.simpleName
                    )
                }
            }
        }

        private suspend fun runSingleItemWorkers(
            singleWorkIndices: List<Int>,
            prefetchedWindow: Map<Pair<Long, Long>, TdApi.Message>,
            sourceIsChannel: Boolean,
            destIsChannel: Boolean,
            fwdOptions: TdApi.MessageSendOptions
        ) {
            val pendingSingleIndices = singleWorkIndices
                .distinct()
                .filter { currentJob.items[it].state == MoveCopyItemState.PENDING }
            if (pendingSingleIndices.isEmpty()) return

            val copyCursor = java.util.concurrent.atomic.AtomicInteger(0)
            val workerCount = MoveCopyEngine.workerCountFor(
                itemSizes = pendingSingleIndices.map { currentJob.items[it].size },
                sourceIsChannel = sourceIsChannel,
                destIsChannel = destIsChannel,
                resumed = currentJob.totalResumeCount > 0
            )
            diagTracker.recordSingleWorkers(planned = workerCount, actual = minOf(workerCount, pendingSingleIndices.size))
            coroutineScope {
                (0 until workerCount).map {
                    async {
                        while (true) {
                            val pos = copyCursor.getAndIncrement()
                            if (pos >= pendingSingleIndices.size) break
                            val idx = pendingSingleIndices[pos]
                            try {
                                processSingleCrossChatItem(idx, prefetchedWindow, fwdOptions)
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.e("DriveRepo", "Cross-chat Move/Copy failed for item index $idx in $jobId: ${t.message}", t)
                                runCatching {
                                    skipItemWithReason(
                                        idx,
                                        MoveCopyErrorKind.UNKNOWN,
                                        t.message?.takeIf { it.isNotBlank() }?.take(120) ?: t.javaClass.simpleName
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        private suspend fun processSingleCrossChatItem(
            idx: Int,
            prefetchedWindow: Map<Pair<Long, Long>, TdApi.Message>,
            fwdOptions: TdApi.MessageSendOptions
        ) {
            var attempt = currentJob.items[idx].attempts
            var forceForwardFallback = false
            while (true) {
                val item = currentJob.items[idx]
                if (item.state != MoveCopyItemState.PENDING) return
                currentFileNameRef.set(item.fileName)
                awaitNetworkAndFloodGate(item.sourceChatId, currentJob.destChatId)
                if (MoveCopyQueuePlanner.hasReachedAttemptCap(attempt)) {
                    skipItemWithReason(idx, MoveCopyErrorKind.NETWORK, "Failed after $attempt attempts (network or Telegram error)")
                    return
                }

                val srcMsgObj = loadSourceMessageForSingleItem(idx, item, attempt, forceForwardFallback, prefetchedWindow)
                if (srcMsgObj == null) {
                    if (currentJob.items[idx].state != MoveCopyItemState.PENDING) return
                    attempt = currentJob.items[idx].attempts
                    continue
                }

                val protectedSource = chats[item.sourceChatId]?.hasProtectedContent == true
                val effectiveDestVf = currentJob.effectiveDestVirtualIdFor(item)
                val existingCaption = extractTdCaption(srcMsgObj)
                val targetCaption = MoveCopyEngine.fitCaptionPreservingMarkers(
                    buildTargetCaption(existingCaption, item.fileName, effectiveDestVf, item.isEncrypted, item.originalTimestamp)
                )
                val formattedCaption = TdApi.FormattedText(targetCaption, emptyArray())

                var confirmedMsg: TdApi.Message? = null
                var tempMsgIdToReplace: Long? = null
                var usedForwardFallback = false

                if (item.sentAtMs > 0L) {
                    val (reconciled, tempId) = reconcileInterruptedSingleItem(idx, item, targetCaption)
                    confirmedMsg = reconciled
                    tempMsgIdToReplace = tempId
                }

                if (confirmedMsg == null) {
                    if (protectedSource) {
                        skipItemWithReason(idx, MoveCopyErrorKind.PROTECTED_CONTENT, "Source chat has protected content (Telegram blocks copying)")
                        return
                    }
                    val sendOutcome = sendAndConfirmSingleItem(
                        idx = idx,
                        item = item,
                        srcMsgObj = srcMsgObj,
                        existingCaption = existingCaption,
                        effectiveDestVf = effectiveDestVf,
                        formattedCaption = formattedCaption,
                        fwdOptions = fwdOptions,
                        forceForwardFallback = forceForwardFallback,
                        protectedSource = protectedSource,
                        currentAttempt = attempt
                    )
                    when (sendOutcome) {
                        is SingleSendStep.Confirmed -> {
                            confirmedMsg = sendOutcome.message
                            tempMsgIdToReplace = sendOutcome.tempMsgIdToReplace
                            usedForwardFallback = sendOutcome.usedForwardFallback
                        }
                        is SingleSendStep.Retry -> {
                            attempt = sendOutcome.nextAttempt
                            forceForwardFallback = sendOutcome.forceForwardFallback
                            continue
                        }
                        is SingleSendStep.DoneOrSkipped -> return
                    }
                }

                val finalMsg = confirmedMsg
                if (finalMsg.chatId != currentJob.destChatId || finalMsg.sendingState != null) {
                    skipItemWithReason(idx, MoveCopyErrorKind.UNKNOWN, "Destination confirmation mismatch")
                    return
                }

                if (usedForwardFallback) {
                    val captionOk = syncForwardFallbackCaption(
                        idx = idx,
                        item = item,
                        finalMsg = finalMsg,
                        tempMsgIdToReplace = tempMsgIdToReplace,
                        targetCaption = targetCaption,
                        formattedCaption = formattedCaption
                    )
                    if (!captionOk) return
                }

                persistConfirmedCrossChatBatch(listOf(ConfirmedCopyRecord(idx, item, finalMsg, tempMsgIdToReplace)))
                if (!currentJob.isCopy) flushConfirmedSourceDeletes(minBatchSize = 20)
                return
            }
        }

        private suspend fun loadSourceMessageForSingleItem(
            idx: Int,
            item: MoveCopyJobItem,
            attempt: Int,
            forceForwardFallback: Boolean,
            prefetchedWindow: Map<Pair<Long, Long>, TdApi.Message>
        ): TdApi.Message? {
            if (attempt == 0 && !forceForwardFallback) {
                prefetchedWindow[item.sourceChatId to item.sourceMessageId]?.let { return it }
            }
            val srcRes = withTimeoutOrNull(30_000L) {
                sendForAccount(slot, TdApi.GetMessage(item.sourceChatId, item.sourceMessageId))
            }
            if (srcRes is TdApi.Message) return srcRes
            if (srcRes is TdApi.Error) {
                val classified = MoveCopyEngine.classifyTdError(srcRes.code, srcRes.message)
                if (classified.kind == MoveCopyErrorKind.PEER_FLOOD) {
                    handlePeerFlood()
                }
                if (classified.kind == MoveCopyErrorKind.FLOOD_WAIT && classified.retryAfterSec != null) {
                    handleFloodSignal(classified.retryAfterSec, "single_getmsg_429")
                    return null
                }
                if (!classified.retryable) {
                    skipItemWithReason(idx, classified.kind, classified.userReason)
                    return null
                }
                val nextAttempt = attempt + 1
                updateItemAt(idx, immediate = false) { it.copy(attempts = nextAttempt) }
                if (MoveCopyQueuePlanner.hasReachedAttemptCap(nextAttempt)) {
                    skipItemWithReason(idx, classified.kind, classified.userReason)
                } else {
                    kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(nextAttempt, null))
                }
                return null
            }
            val nextAttempt = attempt + 1
            updateItemAt(idx, immediate = false) { it.copy(attempts = nextAttempt) }
            if (MoveCopyQueuePlanner.hasReachedAttemptCap(nextAttempt)) {
                skipItemWithReason(idx, MoveCopyErrorKind.NOT_FOUND, "Could not load original message from Telegram")
            } else {
                kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(nextAttempt, null))
            }
            return null
        }

        private suspend fun reconcileInterruptedSingleItem(
            idx: Int,
            item: MoveCopyJobItem,
            targetCaption: String
        ): Pair<TdApi.Message?, Long?> {
            val failedCopyIds = ArrayList<Long>()
            var confirmedMsg: TdApi.Message? = null
            var pendingCandidate: TdApi.Message? = null
            val minDateSec = (item.sentAtMs / 1000L) - MoveCopyQueuePlanner.DEDUP_WINDOW_SLACK_SEC
            var fromMessageId = 0L

            // Paginate up to 10 pages (1,000 messages) stopping early on match or date cutoff (S7).
            for (pageIdx in 0 until MoveCopyPipeline.RESUME_RECONCILE_MAX_PAGES) {
                val histRes = withTimeoutOrNull(25_000L) {
                    sendForAccount(
                        slot,
                        TdApi.GetChatHistory(
                            currentJob.destChatId,
                            fromMessageId,
                            0,
                            MoveCopyPipeline.RESUME_RECONCILE_PAGE_SIZE,
                            false
                        )
                    )
                } as? TdApi.Messages
                val candidates = histRes?.messages.orEmpty().filterNotNull()
                if (candidates.isEmpty()) break

                for (candidate in candidates) {
                    val sendState = when (candidate.sendingState) {
                        null -> MoveCopyQueuePlanner.CandidateSendState.SENT
                        is TdApi.MessageSendingStateFailed -> MoveCopyQueuePlanner.CandidateSendState.FAILED
                        else -> MoveCopyQueuePlanner.CandidateSendState.PENDING
                    }
                    when (
                        MoveCopyQueuePlanner.classifyInterruptedDestinationCopy(
                            item = item,
                            expectedCaption = targetCaption,
                            candidateCaption = extractTdCaption(candidate),
                            candidateDateSec = candidate.date.toLong(),
                            candidateRemoteUniqueId = extractTdRemoteUniqueId(candidate),
                            candidateSendState = sendState
                        )
                    ) {
                        MoveCopyQueuePlanner.InterruptedCopyMatch.CONFIRMED_SENT -> {
                            confirmedMsg = candidate
                            break
                        }
                        MoveCopyQueuePlanner.InterruptedCopyMatch.STILL_PENDING -> {
                            if (pendingCandidate == null) pendingCandidate = candidate
                        }
                        MoveCopyQueuePlanner.InterruptedCopyMatch.FAILED_COPY -> {
                            failedCopyIds.add(candidate.id)
                        }
                        MoveCopyQueuePlanner.InterruptedCopyMatch.NO_MATCH -> Unit
                    }
                }
                if (confirmedMsg != null) break
                val oldest = candidates.minByOrNull { it.id } ?: break
                if (oldest.id == fromMessageId || oldest.date.toLong() < minDateSec) break
                fromMessageId = oldest.id
            }

            if (failedCopyIds.isNotEmpty()) {
                runCatching {
                    sendForAccount(slot, TdApi.DeleteMessages(currentJob.destChatId, failedCopyIds.toLongArray(), true))
                }
                slotDao.deleteItemsByIdsInChat(currentJob.destChatId, failedCopyIds)
            }

            if (confirmedMsg != null) return confirmedMsg to null
            if (pendingCandidate == null) {
                updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                return null to null
            }

            val pMsg = pendingCandidate
            val key = SendKey(slot, currentJob.destChatId, pMsg.id)
            val pDeferred = pendingMessageSends.getOrPut(key) { kotlinx.coroutines.CompletableDeferred() }
            val alreadyDone = completedMessageSends.remove(key)
            val waited = if (alreadyDone != null) {
                alreadyDone
            } else if (failedMessageSends.remove(key) == true) {
                null
            } else {
                val outcome = withTimeoutOrNull(30_000L) {
                    awaitSendOutcome(
                        chatId = currentJob.destChatId,
                        temporaryId = pMsg.id,
                        deferred = pDeferred,
                        slot = slot,
                        pollIntervalMs = 4_000L,
                        skipFolderRefreshOnMiss = true,
                        onSlowWait = { setSlowWait(it) }
                    )
                }
                (outcome as? SendOutcome.Sent)?.message
            }
            if (waited != null && waited.sendingState == null) {
                return waited to pMsg.id
            }
            pendingMessageSends.remove(key)
            runCatching {
                sendForAccount(slot, TdApi.DeleteMessages(currentJob.destChatId, longArrayOf(pMsg.id), true))
            }
            slotDao.deleteItemCompletely(pMsg.id, currentJob.destChatId)
            updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
            return null to null
        }

        private suspend fun sendAndConfirmSingleItem(
            idx: Int,
            item: MoveCopyJobItem,
            srcMsgObj: TdApi.Message,
            existingCaption: String,
            effectiveDestVf: String,
            formattedCaption: TdApi.FormattedText,
            fwdOptions: TdApi.MessageSendOptions,
            forceForwardFallback: Boolean,
            protectedSource: Boolean,
            currentAttempt: Int
        ): SingleSendStep {
            reserveAndWaitForSend(1)
            val sendStartMs = System.currentTimeMillis()
            val inputContent: TdApi.InputMessageContent? = if (!forceForwardFallback) {
                buildCrossChatInputContent(srcMsgObj.content, formattedCaption)
            } else null
            val sendMeta = PendingSendMeta(
                fileName = item.fileName,
                virtualFolderId = effectiveDestVf,
                isEncrypted = item.isEncrypted,
                thumbnailPath = item.thumbnailPath,
                localPath = item.localPath,
                handledByCaller = true,
                originalTimestamp = item.originalTimestamp
            )
            updateItemAt(idx, immediate = false) { it.copy(sentAtMs = System.currentTimeMillis()) }

            var initialSentMsg: TdApi.Message? = null
            var lastClassifiedError: ClassifiedTdError? = null
            var usedForwardFallback = false

            if (inputContent != null) {
                val sendRes = telegramSendGate.withSendPermit(slot, jobCtx) {
                    withSlowPacingIndicator {
                        withTimeoutOrNull(45_000L) {
                            sendCrossChatAndRegisterMeta(
                                slot = slot,
                                destChatId = currentJob.destChatId,
                                request = TdApi.SendMessage(currentJob.destChatId, null, null, null, null, inputContent),
                                sendMeta = sendMeta
                            )
                        }
                    }
                }
                when (sendRes) {
                    is TdApi.Message -> initialSentMsg = sendRes
                    is TdApi.Error -> lastClassifiedError = MoveCopyEngine.classifyTdError(sendRes.code, sendRes.message)
                }
            }

            if (lastClassifiedError?.kind == MoveCopyErrorKind.PEER_FLOOD) {
                updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                handlePeerFlood()
            }
            if (lastClassifiedError?.kind == MoveCopyErrorKind.FLOOD_WAIT && lastClassifiedError.retryAfterSec != null) {
                updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                handleFloodSignal(lastClassifiedError.retryAfterSec, "single_send_429")
                return SingleSendStep.Retry(currentAttempt, forceForwardFallback)
            }
            if (lastClassifiedError != null && (lastClassifiedError.kind == MoveCopyErrorKind.PROTECTED_CONTENT || lastClassifiedError.kind == MoveCopyErrorKind.PERMISSION_DENIED)) {
                skipItemWithReason(idx, lastClassifiedError.kind, lastClassifiedError.userReason)
                return SingleSendStep.DoneOrSkipped
            }

            if (initialSentMsg == null) {
                usedForwardFallback = true
                val keepExistingCaption = MoveCopyQueuePlanner.canFastBatchForwardCaption(
                    existingCaption = existingCaption,
                    fileName = item.fileName,
                    isEncrypted = item.isEncrypted
                )
                awaitNetworkAndFloodGate(item.sourceChatId, currentJob.destChatId)
                val fwdRes = telegramSendGate.withSendPermit(slot, jobCtx) {
                    withSlowPacingIndicator {
                        withTimeoutOrNull(45_000L) {
                            sendCrossChatAndRegisterMeta(
                                slot = slot,
                                destChatId = currentJob.destChatId,
                                request = TdApi.ForwardMessages(
                                    currentJob.destChatId,
                                    null,
                                    item.sourceChatId,
                                    longArrayOf(item.sourceMessageId),
                                    fwdOptions,
                                    true,
                                    !keepExistingCaption
                                ),
                                sendMeta = sendMeta
                            )
                        }
                    }
                }
                when (fwdRes) {
                    is TdApi.Messages -> initialSentMsg = fwdRes.messages?.firstOrNull()
                    is TdApi.Error -> {
                        val cls = MoveCopyEngine.classifyTdError(fwdRes.code, fwdRes.message)
                        lastClassifiedError = cls
                        if (cls.kind == MoveCopyErrorKind.PEER_FLOOD) {
                            updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                            handlePeerFlood()
                        }
                        if (cls.kind == MoveCopyErrorKind.FLOOD_WAIT && cls.retryAfterSec != null) {
                            updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                            handleFloodSignal(cls.retryAfterSec, "single_fwd_429")
                            return SingleSendStep.Retry(currentAttempt, forceForwardFallback)
                        }
                        if (!cls.retryable) {
                            skipItemWithReason(idx, cls.kind, cls.userReason)
                            return SingleSendStep.DoneOrSkipped
                        }
                    }
                }
            }

            if (initialSentMsg == null) {
                val nextAttempt = currentAttempt + 1
                updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L, attempts = nextAttempt) }
                if (MoveCopyQueuePlanner.hasReachedAttemptCap(nextAttempt)) {
                    val err = lastClassifiedError
                    skipItemWithReason(idx, err?.kind ?: MoveCopyErrorKind.NETWORK, err?.userReason ?: "Could not copy after $nextAttempt attempts")
                    return SingleSendStep.DoneOrSkipped
                }
                kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(nextAttempt, null))
                return SingleSendStep.Retry(nextAttempt, forceForwardFallback)
            }

            val tempMsg = initialSentMsg
            if (tempMsg.chatId != currentJob.destChatId) {
                skipItemWithReason(idx, MoveCopyErrorKind.UNKNOWN, "Telegram returned unexpected destination chat")
                return SingleSendStep.DoneOrSkipped
            }
            recentlyCreatedMessageIds[currentJob.destChatId to tempMsg.id] = System.currentTimeMillis()
            val key = SendKey(slot, currentJob.destChatId, tempMsg.id)
            val sendDeferred = if (tempMsg.sendingState != null) {
                pendingMessageSends.getOrPut(key) { kotlinx.coroutines.CompletableDeferred() }
            } else null

            var sendTimedOut = false
            var outcomeError: TdApi.Error? = null
            val confirmedMsg: TdApi.Message? = if (sendDeferred != null) {
                val alreadyDone = completedMessageSends.remove(key)
                if (alreadyDone != null) {
                    alreadyDone
                } else if (failedMessageSends.remove(key) == true) {
                    outcomeError = failedSendErrors.remove(key)
                    null
                } else {
                    val outcome = withTimeoutOrNull(90_000L) {
                        awaitSendOutcome(
                            chatId = currentJob.destChatId,
                            temporaryId = tempMsg.id,
                            deferred = sendDeferred,
                            slot = slot,
                            pollIntervalMs = 4_000L,
                            skipFolderRefreshOnMiss = true,
                            onSlowWait = { setSlowWait(it) }
                        )
                    }
                    when (outcome) {
                        is SendOutcome.Sent -> outcome.message
                        is SendOutcome.Failed -> { outcomeError = outcome.error; null }
                        null -> {
                            val probed = withTimeoutOrNull(10_000L) {
                                sendForAccount(slot, TdApi.GetMessage(currentJob.destChatId, tempMsg.id))
                            } as? TdApi.Message
                            if (probed != null && probed.chatId == currentJob.destChatId && probed.sendingState == null) {
                                probed
                            } else {
                                sendTimedOut = true
                                completedMessageSends.remove(key)
                                null
                            }
                        }
                        else -> null
                    }
                }
            } else {
                tempMsg
            }

            if (confirmedMsg == null || confirmedMsg.sendingState != null) {
                if (!sendTimedOut) {
                    pendingMessageSends.remove(key)
                    pendingSendMetaMap.remove(key)
                    slotDao.deleteItemCompletely(tempMsg.id, currentJob.destChatId)
                    telegramClient.sendToSlot(slot, TdApi.DeleteMessages(currentJob.destChatId, longArrayOf(tempMsg.id), true)) {}
                }
                val cls = outcomeError?.let { MoveCopyEngine.classifyTdError(it.code, it.message) }
                if (cls?.kind == MoveCopyErrorKind.PEER_FLOOD) {
                    updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                    handlePeerFlood()
                }
                if (cls?.kind == MoveCopyErrorKind.FLOOD_WAIT && cls.retryAfterSec != null) {
                    updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                    handleFloodSignal(cls.retryAfterSec, "single_confirm_429")
                    return SingleSendStep.Retry(currentAttempt, forceForwardFallback)
                }
                if (cls != null && !cls.retryable) {
                    skipItemWithReason(idx, cls.kind, cls.userReason)
                    return SingleSendStep.DoneOrSkipped
                }
                if (!usedForwardFallback && !sendTimedOut && !protectedSource) {
                    updateItemAt(idx, immediate = false) { it.copy(sentAtMs = 0L) }
                    return SingleSendStep.Retry(currentAttempt, forceForwardFallback = true)
                }
                val nextAttempt = currentAttempt + 1
                updateItemAt(idx, immediate = false) {
                    it.copy(sentAtMs = if (!sendTimedOut) 0L else it.sentAtMs, attempts = nextAttempt)
                }
                if (MoveCopyQueuePlanner.hasReachedAttemptCap(nextAttempt)) {
                    skipItemWithReason(
                        idx,
                        cls?.kind ?: MoveCopyErrorKind.NETWORK,
                        cls?.userReason ?: if (sendTimedOut) "Send timed out on Telegram" else "Copy failed after $nextAttempt attempts"
                    )
                    return SingleSendStep.DoneOrSkipped
                }
                kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(nextAttempt, null))
                return SingleSendStep.Retry(nextAttempt, forceForwardFallback)
            }

            // Beta.6: feed real confirm latency into proactive brake + emit smooth 1->2->3 count!
            val confirmLatencyMs = (System.currentTimeMillis() - sendStartMs).coerceAtLeast(50L)
            confirmCap.recordSuccess()
            onSmoothItemConfirmed(idx, confirmLatencyMs)
            return SingleSendStep.Confirmed(confirmedMsg, tempMsg.id, usedForwardFallback)
        }

        private suspend fun syncForwardFallbackCaption(
            idx: Int,
            item: MoveCopyJobItem,
            finalMsg: TdApi.Message,
            tempMsgIdToReplace: Long?,
            targetCaption: String,
            formattedCaption: TdApi.FormattedText
        ): Boolean {
            val currentDestCaption = extractTdCaption(finalMsg)
            val captionAlreadyUsable = currentDestCaption == targetCaption ||
                MoveCopyQueuePlanner.canFastBatchForwardCaption(
                    existingCaption = currentDestCaption,
                    fileName = item.fileName,
                    isEncrypted = item.isEncrypted
                )
            var captionSynced = captionAlreadyUsable
            var capAttempt = 0
            var capFloodRetries = 0
            while (!captionSynced && !MoveCopyQueuePlanner.hasReachedAttemptCap(capAttempt) && capFloodRetries < TelegramSendGate.MAX_AUTO_FLOOD_RESUMES_PER_JOB) {
                reserveAndWaitControlRpc(weightItems = 1)
                val capRes = withSlowPacingIndicator {
                    withTimeoutOrNull(45_000L) {
                        sendForAccount(slot, TdApi.EditMessageCaption(currentJob.destChatId, finalMsg.id, null, formattedCaption, false))
                    }
                }
                when (capRes) {
                    is TdApi.Message -> captionSynced = true
                    is TdApi.Error -> {
                        if (MoveCopyQueuePlanner.isMessageNotModified(capRes.code, capRes.message)) {
                            captionSynced = true
                        } else {
                            val cls = MoveCopyEngine.classifyTdError(capRes.code, capRes.message)
                            if (cls.kind == MoveCopyErrorKind.PEER_FLOOD) {
                                handlePeerFlood()
                            }
                            if (cls.kind == MoveCopyErrorKind.FLOOD_WAIT && cls.retryAfterSec != null) {
                                handleFloodSignal(cls.retryAfterSec, "caption_edit_429")
                                capFloodRetries++
                                continue
                            }
                            if (!cls.retryable) break
                            capAttempt++
                            kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(capAttempt, null))
                        }
                    }
                    else -> {
                        capAttempt++
                        kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(capAttempt, null))
                    }
                }
            }
            if (!captionSynced && item.isEncrypted) {
                deleteMessagesConfirmed(slot, currentJob.destChatId, listOf(finalMsg.id))
                slotDao.deleteItemCompletely(finalMsg.id, currentJob.destChatId)
                if (tempMsgIdToReplace != null && tempMsgIdToReplace != finalMsg.id) {
                    slotDao.deleteItemCompletely(tempMsgIdToReplace, currentJob.destChatId)
                }
                skipItemWithReason(idx, MoveCopyErrorKind.CAPTION_LIMIT, "Could not attach [ENC] caption marker (source kept safe)", immediate = true)
                return false
            }
            return true
        }

        private suspend fun flushRemainingCrossChatDeletes() {
            if (currentJob.isCopy) return
            for (pass in 0 until 3) {
                val remainingDeletes = currentJob.items.count { it.state == MoveCopyItemState.COPIED_AWAITING_DELETE }
                if (remainingDeletes == 0) break
                flushConfirmedSourceDeletes(minBatchSize = 1)
                if (currentJob.items.none { it.state == MoveCopyItemState.COPIED_AWAITING_DELETE }) break
                kotlinx.coroutines.delay(MoveCopyQueuePlanner.computeBackoffMs(pass, null))
            }
            val unconfirmedDeletes = currentJob.items.indices.filter {
                currentJob.items[it].state == MoveCopyItemState.COPIED_AWAITING_DELETE
            }
            if (unconfirmedDeletes.isNotEmpty()) {
                mutateJob(immediate = true) { job ->
                    val nextItems = job.items.toMutableList()
                    for (idx in unconfirmedDeletes) {
                        nextItems[idx] = nextItems[idx].copy(
                            state = MoveCopyItemState.SKIPPED,
                            errorKind = MoveCopyErrorKind.PERMISSION_DENIED,
                            errorReason = "Copied to destination, but source delete was not confirmed"
                        )
                    }
                    job.copy(items = nextItems)
                }
            }
        }

        private suspend fun finalizeIfComplete() {
            val finalJob = currentJob
            if (!finalJob.isComplete || isCancelled()) return
            val reasons = finalJob.skipReasonCounts()
            runCatching { moveCopyJobStore.delete(jobId) }
            moveCopyJobMutexes.remove(jobId)
            pausedJobs.update { list -> list.filterNot { it.jobId == jobId } }
            // Q3 + Q4: publish honest terminal summary for ~2.5s then auto-disappear.
            val cleanAllDone = finalJob.doneCount == finalJob.totalCount && finalJob.skippedCount == 0
            val terminalPhase = when {
                cleanAllDone -> OperationPhase.COMPLETED
                finalJob.doneCount > 0 -> OperationPhase.PARTIAL
                else -> OperationPhase.FAILED
            }
            val terminalBytes = finalJob.doneBytes
            val totalBytes = finalJob.totalBytes
            // Beta.6 rule: Copy/Move terminal percentage strictly by completed FILE COUNT (100% ONLY on clean all-done).
            val terminalPct = finalJob.fileCountPercentage
            val terminalFrac = when {
                cleanAllDone -> 1f
                finalJob.totalCount > 0 -> (finalJob.doneCount.toFloat() / finalJob.totalCount.toFloat()).coerceIn(0f, 0.99f)
                else -> 0f
            }
            transferRepository.finishBackgroundOpWithShortDisplay(
                TransferRepository.BackgroundOpProgress(
                    opId = jobId,
                    slot = slot,
                    kind = kind,
                    destLabel = finalJob.destLabel,
                    completed = finalJob.doneCount,
                    total = finalJob.totalCount,
                    startedAtMs = finalJob.createdAt,
                    skippedCount = finalJob.skippedCount,
                    completedBytes = terminalBytes,
                    totalBytes = totalBytes,
                    percentageOverride = terminalPct,
                    progressFractionOverride = terminalFrac,
                    isIndeterminate = false,
                    phase = terminalPhase
                )
            )
            transferRepository.emitBackgroundOpCompleted(
                TransferRepository.BackgroundOpCompletion(
                    opId = jobId,
                    kind = kind,
                    completed = finalJob.doneCount,
                    skipped = finalJob.skippedCount,
                    destLabel = finalJob.destLabel,
                    skipReasons = reasons
                )
            )
            val offerChatId = finalJob.sourceChannelToOfferDelete
            if (!finalJob.isCopy && offerChatId != null && finalJob.skippedCount == 0 && finalJob.doneCount == finalJob.totalCount && finalJob.doneCount > 0) {
                _channelDeleteOffer.value = ChannelDeleteOffer(
                    channelChatId = offerChatId,
                    channelName = finalJob.sourceChannelName ?: "Channel",
                    movedCount = finalJob.doneCount
                )
            }
            val callback = moveCopyCallbacks.remove(jobId)
            val summaryText = MoveCopyEngine.formatCompletionSummary(
                isCopy = finalJob.isCopy,
                doneCount = finalJob.doneCount,
                skippedCount = finalJob.skippedCount,
                skipReasons = reasons,
                destLabel = finalJob.destLabel
            )
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (finalJob.skippedCount > 0) {
                    Toast.makeText(context, summaryText, Toast.LENGTH_LONG).show()
                }
                callback?.invoke(finalJob.doneCount)
            }
        }
    }

    private sealed class SingleSendStep {
        data class Confirmed(
            val message: TdApi.Message,
            val tempMsgIdToReplace: Long,
            val usedForwardFallback: Boolean
        ) : SingleSendStep()
        data class Retry(val nextAttempt: Int, val forceForwardFallback: Boolean) : SingleSendStep()
        data object DoneOrSkipped : SingleSendStep()
    }

    fun moveItems(fromChatId: Long, toChatId: Long, messageIds: List<Long>) {
        scope.launch {
            try {
                val entities = messageIds.mapNotNull { id -> driveDao.getItemById(id, fromChatId) }
                val files = entities.map { entity ->
                    DriveItem.File(
                        id = entity.id,
                        parentChatId = entity.parentChatId,
                        name = entity.name,
                        size = entity.size,
                        mimeType = entity.mimeType,
                        telegramFileId = entity.telegramFileId,
                        thumbnailPath = entity.thumbnailPath,
                        localPath = entity.localPath,
                        isStarred = entity.isStarred,
                        remoteUniqueId = entity.remoteUniqueId ?: "",
                        splitGroupId = entity.splitGroupId,
                        totalParts = entity.totalParts,
                        virtualParentId = entity.virtualParentId,
                        isEncrypted = entity.isEncrypted,
                        createdAt = entity.createdAt
                    )
                }
                val dest = MoveCopyDestination(
                    label = "",
                    isRoot = (toChatId == 0L || toChatId == savedMessagesChatId),
                    isVirtual = false,
                    targetChatId = if (toChatId == 0L) savedMessagesChatId else toChatId,
                    targetVirtualId = "0"
                )
                moveOrCopyItems(files, dest, isCopy = false)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e("DriveRepo", "moveItems failed: ${t.message}", t)
            }
        }
    }

    /**
     * Routes legacy channel folder moves through the unified durable Copy/Move job engine
     * (never bypasses pacing/journal, never automatically calls TdApi.DeleteChat on the source channel).
     */
    fun moveFolderContentsAndDelete(fromFolderChatId: Long, toChatId: Long, targetVirtualId: String = "0") {
        scope.launch {
            try {
                val resolvedDestChat = if (toChatId == 0L) savedMessagesChatId else toChatId
                if (resolvedDestChat == 0L || resolvedDestChat == fromFolderChatId) {
                    showFolderMoveIncomplete()
                    return@launch
                }
                val folderEntity = driveDao.getItemById(fromFolderChatId, savedMessagesChatId)
                val folderItem = DriveItem.Folder(
                    id = fromFolderChatId,
                    parentChatId = savedMessagesChatId,
                    name = folderEntity?.name ?: "Folder",
                    telegramChatId = fromFolderChatId,
                    isStarred = folderEntity?.isStarred == true,
                    isVirtual = false
                )
                val dest = MoveCopyDestination(
                    label = "",
                    isRoot = resolvedDestChat == savedMessagesChatId && targetVirtualId == "0",
                    isVirtual = targetVirtualId != "0",
                    targetChatId = resolvedDestChat,
                    targetVirtualId = targetVirtualId
                )
                moveOrCopyItems(listOf(folderItem), dest, isCopy = false)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e("DriveRepo", "moveFolderContentsAndDelete failed: ${t.message}", t)
                runCatching { showFolderMoveIncomplete() }
            }
        }
    }

    /** Messages of a channel folder that are worth moving (files and text, not "channel created" notices). */
    private fun isMovableFolderContent(content: TdApi.MessageContent?): Boolean = when (content) {
        is TdApi.MessageDocument, is TdApi.MessagePhoto, is TdApi.MessageVideo, is TdApi.MessageAudio,
        is TdApi.MessageAnimation, is TdApi.MessageVoiceNote, is TdApi.MessageVideoNote, is TdApi.MessageText -> true
        else -> false
    }

    private suspend fun showFolderMoveIncomplete() {
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.folder_move_incomplete, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * The final message for [sent] once Telegram confirmed it, or null when the send failed or was not
     * confirmed within [timeoutMs].
     */
    private suspend fun confirmSentMessage(chatId: Long, sent: TdApi.Message, timeoutMs: Long, slot: String): TdApi.Message? {
        if (sent.chatId != chatId || sent.sendingState is TdApi.MessageSendingStateFailed) return null
        if (sent.sendingState == null) return sent
        completedMessageSends.remove(SendKey(slot, chatId, sent.id))?.let { return it }
        if (failedMessageSends.remove(SendKey(slot, chatId, sent.id)) == true) return null
        val deferred = pendingMessageSends.getOrPut(SendKey(slot, chatId, sent.id)) { kotlinx.coroutines.CompletableDeferred() }
        // The answer may have arrived while the waiter was being registered.
        completedMessageSends.remove(SendKey(slot, chatId, sent.id))?.let { pendingMessageSends.remove(SendKey(slot, chatId, sent.id)); return it }
        if (failedMessageSends.remove(SendKey(slot, chatId, sent.id)) == true) { pendingMessageSends.remove(SendKey(slot, chatId, sent.id)); return null }
        if (timeoutMs <= 0L) { pendingMessageSends.remove(SendKey(slot, chatId, sent.id)); return null }
        val confirmed = withTimeoutOrNull(timeoutMs) { (awaitSendOutcome(chatId, sent.id, deferred, slot = slot) as? SendOutcome.Sent)?.message }
            ?: completedMessageSends[SendKey(slot, chatId, sent.id)]
        // Forget the answer once it was used (the update handler always records it).
        completedMessageSends.remove(SendKey(slot, chatId, sent.id))
        if (confirmed == null) pendingMessageSends.remove(SendKey(slot, chatId, sent.id))
        return confirmed?.takeIf { it.chatId == chatId && it.sendingState == null }
    }

    fun getInternalCacheSize(): Flow<Long> = kotlinx.coroutines.flow.flow {
        // Initial emit on IO dispatcher, then refresh every 30 s while Settings is open (#27).
        emit(calculateTotalStorage())
        while (true) {
            kotlinx.coroutines.delay(30_000L)
            emit(calculateTotalStorage())
        }
    }.flowOn(Dispatchers.IO)

    private fun calculateTotalStorage(): Long {
        return calculateDirectorySize(context.cacheDir) + 
               (calculateDirectorySize(context.filesDir) - calculateDirectorySize(File(context.filesDir, "offline_files"))).coerceAtLeast(0L) +
               (context.externalCacheDir?.let { calculateDirectorySize(it) } ?: 0L) +
               (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                   calculateDirectorySize(context.noBackupFilesDir) + calculateDirectorySize(context.codeCacheDir)
               } else 0L)
    }

    private fun calculateDirectorySize(directory: File?): Long {
        if (directory == null || !directory.exists()) return 0L
        var size: Long = 0
        try {
            val files = directory.listFiles() ?: return 0L
            for (file in files) {
                size += if (file.isDirectory) calculateDirectorySize(file) else file.length()
            }
        } catch (e: Exception) { }
        return size
    }

    fun clearDatabaseLocalPaths(onlyThumbnails: Boolean = false, onlyFiles: Boolean = false) {
        completedFilePathCache.clear()
        scope.launch {
            if (onlyThumbnails) driveDao.clearAllThumbnailPaths()
            else if (onlyFiles) driveDao.clearAllLocalPaths()
            else {
                driveDao.clearAllLocalPaths()
                driveDao.clearAllThumbnailPaths()
            }
        }
    }

    private fun classifyCloudFileCategory(mimeType: String, fileName: String): String {
        val mime = mimeType.lowercase()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("image/") || ext in setOf(
                "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "svg", "dng", "raw", "ico", "tiff", "tif"
            ) -> "Images"

            mime.startsWith("video/") || ext in setOf(
                "mp4", "mkv", "avi", "mov", "webm", "flv", "3gp", "m4v", "ts", "mpeg", "mpg", "wmv"
            ) -> "Videos"

            mime.startsWith("audio/") || ext in setOf(
                "mp3", "wav", "flac", "aac", "ogg", "m4a", "opus", "wma", "amr", "alac", "aiff"
            ) -> "Audio"

            mime.contains("android.package-archive") || ext in setOf(
                "apk", "xapk", "apks", "apkm"
            ) -> "APKs"

            mime.startsWith("application/pdf") ||
                mime.startsWith("text/") ||
                mime.contains("document") ||
                mime.contains("sheet") ||
                mime.contains("presentation") ||
                mime.contains("msword") ||
                mime.contains("excel") ||
                mime.contains("powerpoint") ||
                ext in setOf(
                    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
                    "txt", "csv", "rtf", "epub", "odt", "ods", "odp", "md", "json", "xml"
                ) -> "Documents"

            else -> "Others"
        }
    }

    @OptIn(FlowPreview::class)
    fun getCloudFileTypeStats(): Flow<List<DriveDao.FileTypeStat>> {
        return combine(
            driveDao.observeActiveFilesRevision().distinctUntilChanged(),
            foldersMetaFlow,
            _folderColorVersion
        ) { _, meta, _ -> meta }
            .coalesceAfterFirst { 150L }
            .map { meta ->
                val activeCatAggs = driveDao.getActiveNonSplitCloudCategoryAggregates().filter { row ->
                    isFileContainerInActiveDrive(
                        row.parentChatId,
                        row.virtualParentId,
                        meta.allFoldersById,
                        meta.allVirtualFoldersById
                    )
                }
                val activeSplitRows = loadSplitPartsPaged(includeTrashed = false).filter { row ->
                    !row.isTrashed &&
                        !currentManifest.trashedFileIds.containsKey("${row.parentChatId}_${row.id}") &&
                        !(row.parentChatId == savedMessagesChatId && currentManifest.trashedFileIds.containsKey("0_${row.id}")) &&
                        isFileContainerInActiveDrive(
                            row.parentChatId,
                            row.virtualParentId,
                            meta.allFoldersById,
                            meta.allVirtualFoldersById
                        )
                }
                val splits = AggregateFolderStatsIndex.buildSplitIndexFromRows(activeSplitRows)
                CloudCategoryStatsComputer.compute(
                    nonSplitCategoryAggs = activeCatAggs,
                    activeSplitHeadRows = activeSplitRows,
                    splitSizeResolver = { head ->
                        resolveSplitLogicalSize(head.parentChatId, head.splitGroupId, head.totalParts, head.size, splits)
                    },
                    categoryClassifier = ::classifyCloudFileCategory
                )
            }
            .distinctUntilChanged()
            .retryWhen { error, attempt ->
                if (error !is Exception || error is kotlinx.coroutines.CancellationException) return@retryWhen false
                CrashLog.record("cloud_stats failed ${error.javaClass.simpleName} attempt=${attempt + 1}")
                if (attempt >= VerificationPolicy.FLOW_MAX_RETRIES) return@retryWhen false
                kotlinx.coroutines.delay(VerificationPolicy.flowRetryBackoffMs(attempt))
                true
            }
            .flowOn(Dispatchers.Default)
    }

    fun getTotalStorageUsed(): Flow<Long> = getCloudFileTypeStats().map { stats ->
        stats.sumOf { it.totalSize }
    }

    fun isChatSecure(chatId: Long): Boolean = currentManifest.secureFolderChatIds.contains(chatId)
    fun isVirtualFolderSecure(virtualId: String): Boolean = currentManifest.virtualFolders[virtualId]?.isSecure == true
    fun getVirtualFolderName(virtualId: String): String? =
        currentManifest.virtualFolders[virtualId]?.name
            ?: _optimisticFolders.value.firstOrNull { it.folder.virtualId == virtualId }?.folder?.name
    fun getParentVirtualId(virtualId: String): String {
        val pid = currentManifest.virtualFolders[virtualId]?.parentId
            ?: _optimisticFolders.value.firstOrNull { it.folder.virtualId == virtualId }?.targetVirtualParentId
            ?: "0"
        return if (pid.startsWith("vf_") && !currentManifest.deletedFolderIds.containsKey(pid)) pid else "0"
    }
    fun getSavedMessagesChatId(): Long = savedMessagesChatId

    /**
     * Starts the foreground service that keeps uploads/downloads alive. Android 12+ refuses this while
     * the app is in the background (ForegroundServiceStartNotAllowedException): that must never stop
     * an upload, so the error is only logged. Returns whether the start was accepted.
     */
    private fun startTransferService(): Boolean {
        return try {
            val intent = Intent(context, com.awd.teledrive.data.service.TransferService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (e: Exception) {
            Log.w("DriveRepo", "Transfer service could not start now: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun parseSplitMetadata(caption: String): SplitMetadata? =
        SplitCaption.parseSplitMetadata(caption)?.let { SplitMetadata(it.groupId, it.partIndex, it.totalParts, it.originalName) }

    private fun parseOriginalTimestampTag(caption: String): Long? =
        SplitCaption.parseOriginalTimestampTag(caption)

    private fun parseVirtualFolderTag(caption: String): String? =
        SplitCaption.parseVirtualFolderTag(caption)

    private fun cleanEncryptedFileName(fileName: String): String {
        return fileName.replace(Regex("^enc_\\d+_"), "").replace(Regex("^enc_"), "")
    }

    private data class SplitMetadata(val groupId: String, val partIndex: Int, val totalParts: Int, val originalName: String)

    // =========================================================================
    // AUTOSYNC ENGINE HELPERS (Synchronous / Coroutine-based)
    // =========================================================================

    data class RemoteFolderOption(
        val displayName: String,
        val fullPath: String,
        val chatId: Long,
        val virtualFolderId: String,
        val parentVirtualId: String,
        val folderKey: String = if (fullPath == "/") "ROOT" else if (virtualFolderId != "0" && virtualFolderId.isNotBlank()) virtualFolderId else "ch_$chatId",
        val parentFolderKey: String = if (fullPath == "/") "" else if (parentVirtualId.isNotBlank() && parentVirtualId != "0") parentVirtualId else "ROOT"
    )

    suspend fun ensureReadyChatIdSuspend(): Long {
        if (savedMessagesChatId != 0L) return savedMessagesChatId
        val meObj = sendTdSuspend(TdApi.GetMe())
        if (meObj is TdApi.User) {
            val chatObj = sendTdSuspend(TdApi.CreatePrivateChat(meObj.id, false))
            if (chatObj is TdApi.Chat) {
                savedMessagesChatId = chatObj.id
                _savedMessagesChatIdFlow.value = chatObj.id
                saveLocalManifest()
                return chatObj.id
            }
        }
        return savedMessagesChatId
    }

    suspend fun getAllSelectableRemoteFoldersSuspend(): List<RemoteFolderOption> {
        val rootChat = ensureReadyChatIdSuspend()
        val result = mutableListOf<RemoteFolderOption>()
        result.add(
            RemoteFolderOption(
                displayName = "/ (Root - My Drive)",
                fullPath = "/",
                chatId = rootChat,
                virtualFolderId = "0",
                parentVirtualId = "",
                folderKey = "ROOT",
                parentFolderKey = ""
            )
        )

        val allItems = driveDao.getAllItemsSync().filter { !it.isTrashed }
        val channelFolders = allItems.filter {
            it.isFolder && !it.isVirtual && it.id != rootChat && it.id != 0L &&
                !currentManifest.trashedFolderIds.containsKey(it.id.toString())
        }
        val virtualFoldersMap = synchronized(manifestLock) {
            currentManifest.virtualFolders.filterKeys { vid ->
                !currentManifest.deletedFolderIds.containsKey(vid) &&
                    !currentManifest.trashedFolderIds.containsKey(vid)
            }
        }

        // Track canonical folder key per (parentFolderKey, normalizedName) so duplicate folders are merged cleanly
        val canonicalKeyByParentAndName = LinkedHashMap<Pair<String, String>, RemoteFolderOption>()
        val duplicateKeyRemap = HashMap<String, String>()

        channelFolders
            .sortedBy { it.name.trim().lowercase() }
            .forEach { ch ->
                val cleanName = ch.name.trim().trim('/').ifBlank { "Folder_${ch.id}" }
                val rawKey = "ch_${ch.id}"
                val dedupKey = "ROOT" to cleanName.lowercase()
                val existing = canonicalKeyByParentAndName[dedupKey]
                if (existing == null) {
                    val opt = RemoteFolderOption(
                        displayName = cleanName,
                        fullPath = "/$cleanName",
                        chatId = ch.id,
                        virtualFolderId = "0",
                        parentVirtualId = "0",
                        folderKey = rawKey,
                        parentFolderKey = "ROOT"
                    )
                    canonicalKeyByParentAndName[dedupKey] = opt
                    result.add(opt)
                } else {
                    duplicateKeyRemap[rawKey] = existing.folderKey
                    duplicateKeyRemap[ch.id.toString()] = existing.folderKey
                }
            }

        fun resolveParentKey(rawPid: String): String {
            val pid = rawPid.trim()
            val mappedPid = duplicateKeyRemap[pid] ?: pid
            return when {
                mappedPid.isBlank() || mappedPid == "0" || mappedPid == rootChat.toString() -> "ROOT"
                mappedPid.startsWith("ch_") -> mappedPid
                mappedPid.startsWith("vf_") -> {
                    if (virtualFoldersMap.containsKey(mappedPid) || duplicateKeyRemap.containsKey(pid)) {
                        duplicateKeyRemap[pid] ?: mappedPid
                    } else {
                        "ROOT"
                    }
                }
                else -> {
                    val chId = mappedPid.toLongOrNull()
                    if (chId != null && channelFolders.any { it.id == chId }) {
                        duplicateKeyRemap["ch_$chId"] ?: "ch_$chId"
                    } else {
                        "ROOT"
                    }
                }
            }
        }

        // Process virtual folders in topological order (parents before children)
        val validVfs = virtualFoldersMap.values
            .filter { !it.name.startsWith("Recovered_") && isVirtualFolderOrAncestorTrashed(it.id) == null }

        fun getDepth(vf: VirtualFolder, visited: Set<String> = emptySet()): Int {
            if (vf.id in visited) return 0
            val pid = vf.parentId.trim()
            val parentVf = if (pid.startsWith("vf_")) virtualFoldersMap[pid] else null
            return if (parentVf != null) 1 + getDepth(parentVf, visited + vf.id) else 0
        }

        val sortedVfs = validVfs.sortedWith(
            compareBy<VirtualFolder> { getDepth(it) }
                .thenBy { it.name.trim().lowercase() }
                .thenBy { it.createdAt }
        )

        val optionByFolderKey = HashMap<String, RemoteFolderOption>()
        result.forEach { optionByFolderKey[it.folderKey] = it }

        for (vf in sortedVfs) {
            val cleanName = vf.name.trim().trim('/').ifBlank { continue }
            val parentKey = resolveParentKey(vf.parentId)
            val parentOpt = optionByFolderKey[parentKey] ?: result.first()
            val effectiveParentKey = parentOpt.folderKey
            val resolvedChatId = if (parentOpt.folderKey == "ROOT") rootChat else parentOpt.chatId

            val dedupKey = effectiveParentKey to cleanName.lowercase()
            val existing = canonicalKeyByParentAndName[dedupKey]
            if (existing != null) {
                // Prefer virtualFolderId if existing was a channel or older duplicate, and remap children to existing
                duplicateKeyRemap[vf.id] = existing.folderKey
            } else {
                val fullPath = if (parentOpt.fullPath == "/") {
                    "/$cleanName"
                } else {
                    "${parentOpt.fullPath.trimEnd('/')}/$cleanName"
                }
                val opt = RemoteFolderOption(
                    displayName = cleanName,
                    fullPath = fullPath,
                    chatId = resolvedChatId,
                    virtualFolderId = vf.id,
                    parentVirtualId = if (effectiveParentKey == "ROOT") "0" else effectiveParentKey,
                    folderKey = vf.id,
                    parentFolderKey = effectiveParentKey
                )
                canonicalKeyByParentAndName[dedupKey] = opt
                optionByFolderKey[opt.folderKey] = opt
                result.add(opt)
            }
        }

        return result
    }

    suspend fun resolveSyncTargetFolderSuspend(
        remotePathDisplay: String,
        preferredChatId: Long,
        preferredVfId: String
    ): Pair<Long, String> {
        val rootChat = ensureReadyChatIdSuspend()
        if (rootChat == 0L) return 0L to "0"

        val cleanPath = remotePathDisplay
            .trim()
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("/")

        if (cleanPath.isEmpty() ||
            cleanPath.equals("(Root - My Drive)", ignoreCase = true) ||
            cleanPath.equals("My Drive", ignoreCase = true)
        ) {
            return rootChat to "0"
        }

        // Check if existing selectable folders already have an exact path match
        val allSelectable = getAllSelectableRemoteFoldersSuspend()
        val normalizedTargetPath = "/$cleanPath"
        val exactMatch = allSelectable.firstOrNull {
            it.fullPath.equals(normalizedTargetPath, ignoreCase = true)
        }
        if (exactMatch != null) {
            val chat = if (exactMatch.chatId == 0L) rootChat else exactMatch.chatId
            return chat to exactMatch.virtualFolderId.ifBlank { "0" }
        }

        // Check if first segment is a physical channel folder
        val segments = cleanPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val firstSegment = segments.first()
        val topChannel = allSelectable.firstOrNull {
            it.parentFolderKey == "ROOT" &&
                it.virtualFolderId == "0" &&
                it.chatId != rootChat &&
                it.displayName.equals(firstSegment, ignoreCase = true)
        }

        return if (topChannel != null) {
            if (segments.size == 1) {
                topChannel.chatId to "0"
            } else {
                val subRelPath = segments.drop(1).joinToString("/")
                val vfId = ensureVirtualFolderPathSuspend(topChannel.chatId, "0", subRelPath)
                topChannel.chatId to vfId
            }
        } else {
            val vfId = ensureVirtualFolderPathSuspend(rootChat, "0", cleanPath)
            rootChat to vfId
        }
    }

    suspend fun ensureVirtualFolderPathSuspend(
        baseChatId: Long,
        baseVirtualFolderId: String,
        relativeFolderPath: String
    ): String {
        val cleanRel = relativeFolderPath.trim().trim('/').replace('\\', '/')
        val initialParent = when {
            baseVirtualFolderId.isNotBlank() && baseVirtualFolderId != "0" -> baseVirtualFolderId
            baseChatId != 0L && baseChatId != savedMessagesChatId -> baseChatId.toString()
            else -> "0"
        }
        if (cleanRel.isEmpty()) return if (initialParent.startsWith("vf_")) initialParent else "0"

        val segments = cleanRel.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        var currentParentId = initialParent

        for (segment in segments) {
            val existingVf = synchronized(manifestLock) {
                currentManifest.virtualFolders.values.firstOrNull { vf ->
                    !vf.name.startsWith("Recovered_") &&
                        !currentManifest.deletedFolderIds.containsKey(vf.id) &&
                        !currentManifest.trashedFolderIds.containsKey(vf.id) &&
                        vf.parentId.trim() == currentParentId &&
                        vf.name.trim().equals(segment, ignoreCase = true)
                }
            }
            if (existingVf != null) {
                currentParentId = existingVf.id
            } else {
                val newId = "vf_${System.nanoTime()}"
                val nowSec = System.currentTimeMillis() / 1000
                val newFolder = VirtualFolder(
                    id = newId,
                    name = segment,
                    parentId = currentParentId,
                    createdAt = nowSec,
                    type = "virtual_folder",
                    isSecure = false,
                    updatedAt = nowSec
                )
                synchronized(manifestLock) {
                    val updated = currentManifest.virtualFolders.toMutableMap()
                    updated[newId] = newFolder
                    currentManifest = currentManifest.copy(virtualFolders = updated, updatedAt = nowSec)
                    saveLocalManifest()
                }
                if (savedMessagesChatId != 0L) {
                    val metaJson = json.encodeToString(newFolder)
                    val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
                    val msgObj = sendTdSuspend(
                        TdApi.SendMessage(
                            savedMessagesChatId,
                            null,
                            null,
                            null,
                            null,
                            TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true)
                        )
                    )
                    if (msgObj is TdApi.Message) {
                        synchronized(manifestLock) {
                            val updatedMeta = currentManifest.folderMetadataIds.toMutableMap()
                            updatedMeta[newId] = msgObj.id
                            currentManifest = currentManifest.copy(folderMetadataIds = updatedMeta)
                            saveLocalManifest()
                        }
                    }
                }
                currentParentId = newId
            }
        }
        val entities = buildVirtualFolderEntities()
        driveDao.syncVirtualFolders(entities)
        saveCloudManifest()
        return if (currentParentId.startsWith("vf_")) currentParentId else "0"
    }

    suspend fun getRemoteTreeFilesForSyncSuspend(
        baseChatId: Long,
        baseVirtualFolderId: String,
        includeSubfolders: Boolean
    ): List<Pair<String, DriveItemEntity>> {
        val rootChat = ensureReadyChatIdSuspend()
        val effectiveChatId = if (baseChatId == 0L) rootChat else baseChatId
        val trashedFileKeys = synchronized(manifestLock) {
            currentManifest.trashedFileIds.keys.toSet()
        }
        val allItems = driveDao.getAllItemsSync().filter { item ->
            !item.isTrashed &&
                !trashedFileKeys.contains("${item.parentChatId}_${item.id}") &&
                !trashedFileKeys.contains(item.id.toString())
        }
        val activeVfMap = synchronized(manifestLock) {
            currentManifest.virtualFolders.filterKeys { vid ->
                !currentManifest.deletedFolderIds.containsKey(vid) &&
                    !currentManifest.trashedFolderIds.containsKey(vid)
            }
        }

        val result = mutableListOf<Pair<String, DriveItemEntity>>()

        // Also include equivalent duplicate virtual folders sharing the same parent and trimmed name
        fun findEquivalentVfIds(vfId: String): Set<String> {
            if (vfId == "0" || !vfId.startsWith("vf_")) return setOf(vfId)
            val targetVf = activeVfMap[vfId] ?: return setOf(vfId)
            val targetName = targetVf.name.trim()
            val targetParent = targetVf.parentId.trim()
            return activeVfMap.values
                .filter {
                    it.parentId.trim() == targetParent &&
                        it.name.trim().equals(targetName, ignoreCase = true)
                }
                .map { it.id }
                .toSet() + vfId
        }

        fun collectAt(chatId: Long, vfId: String, relPrefix: String, visited: Set<String>) {
            val equivalentVfIds = findEquivalentVfIds(vfId)
            val filesHere = allItems.filter { item ->
                !item.isFolder && (
                    if (vfId != "0" && vfId.startsWith("vf_")) {
                        item.virtualParentId in equivalentVfIds
                    } else {
                        item.parentChatId == chatId &&
                            (item.virtualParentId.isNullOrEmpty() || item.virtualParentId == "0" || item.virtualParentId == chatId.toString())
                    }
                )
            }
            filesHere.forEach { fileEntity ->
                val cleanFileName = fileEntity.name.trim()
                if (cleanFileName.isNotEmpty()) {
                    val relPath = if (relPrefix.isEmpty()) cleanFileName else "$relPrefix/$cleanFileName"
                    result.add(relPath to fileEntity)
                }
            }

            if (includeSubfolders) {
                val expectedParentKeys = when {
                    vfId != "0" && vfId.startsWith("vf_") -> equivalentVfIds
                    chatId != rootChat && chatId != 0L -> setOf(chatId.toString())
                    else -> setOf("0", "")
                }
                val childVfs = activeVfMap.values.filter { vf ->
                    vf.parentId.trim() in expectedParentKeys &&
                        vf.id !in visited &&
                        !vf.name.startsWith("Recovered_")
                }
                // Group child VFs by trimmed lowercase name so duplicate subfolders are traversed cleanly together
                childVfs.groupBy { it.name.trim().lowercase() }.values.forEach { sameNameGroup ->
                    val primaryChild = sameNameGroup.first()
                    val cleanSubName = primaryChild.name.trim().trim('/')
                    if (cleanSubName.isNotEmpty()) {
                        val nextPrefix = if (relPrefix.isEmpty()) cleanSubName else "$relPrefix/$cleanSubName"
                        val groupIds = sameNameGroup.map { it.id }.toSet()
                        collectAt(chatId, primaryChild.id, nextPrefix, visited + groupIds)
                    }
                }
            }
        }

        collectAt(effectiveChatId, baseVirtualFolderId.ifBlank { "0" }, "", emptySet())
        return result
    }

    fun cancelAllSyncTransfers() {
        // 1. Immediately abort all active TDLib sync uploads & delete unsent temporary messages
        val uploadsSnapshot = activeSyncUploads.entries.toList()
        activeSyncUploads.clear()
        uploadsSnapshot.forEach { (syncKey, info) ->
            val (key, tdFileId) = info
            val (_, chatId, tempMsgId) = key
            if (tempMsgId != 0L && chatId != 0L) {
                pendingSendMetaMap.remove(key)
                pendingMessageSends.remove(key)?.complete(null)
                completedMessageSends.remove(key)
                telegramClient.send(TdApi.DeleteMessages(chatId, longArrayOf(tempMsgId), true)) {}
                scope.launch {
                    try {
                        driveDao.deleteItemCompletely(tempMsgId, chatId)
                    } catch (_: Exception) {}
                }
            }
            if (tdFileId != 0) {
                telegramClient.send(TdApi.CancelPreliminaryUploadFile(tdFileId)) {}
            }
            transferRepository.removeTransfer(syncKey)
        }

        // 2. Immediately abort all active TDLib sync downloads
        val downloadsSnapshot = activeSyncDownloadFileIds.toList()
        activeSyncDownloadFileIds.clear()
        downloadsSnapshot.forEach { fileId ->
            if (fileId != 0) {
                telegramClient.send(TdApi.CancelDownloadFile(fileId, false)) {}
            }
        }
    }

    fun flushSyncManifest() {
        saveLocalManifest()
        saveCloudManifest()
    }

    suspend fun uploadFileForSyncSuspend(
        localFile: File,
        targetChatId: Long,
        targetVirtualFolderId: String,
        originalTimestampMillis: Long,
        onProgress: ((Float) -> Unit)? = null
    ): Long? {
        if (!localFile.exists() || !localFile.isFile) return null
        val syncSlot = activeSlot()
        val rootChat = ensureReadyChatIdSuspend()
        val resolvedChatId = if (targetChatId == 0L) rootChat else targetChatId
        if (resolvedChatId == 0L) return null

        val resolvedVfId = targetVirtualFolderId.ifBlank { "0" }
        val origTs = if (originalTimestampMillis > 0L) originalTimestampMillis else FileUtils.extractOriginalTimestampMillis(localFile)
        val fileLength = localFile.length()

        // For files > 1.95 GB, delegate to standard split upload
        if (fileLength > FileUtils.MAX_FILE_SIZE) {
            uploadFile(
                filePath = localFile.absolutePath,
                originalFileName = localFile.name,
                chatId = resolvedChatId,
                virtualFolderId = resolvedVfId
            )
            return -1L
        }

        val vfTag = if (resolvedVfId != "0") "[VF:$resolvedVfId]" else ""
        val otimeTag = "[OTIME:$origTs]"
        val tags = listOf(vfTag, otimeTag).filter { it.isNotEmpty() }.joinToString("")
        val captionStr = if (tags.isNotEmpty()) "${localFile.name} $tags" else localFile.name

        val isSecure = isChatSecure(resolvedChatId) || (resolvedVfId != "0" && isVirtualFolderSecure(resolvedVfId))
        val tempId = "sync_up_${System.nanoTime()}"

        var tempEncFile: File? = null
        var tempMsgId: Long = 0L
        var tdFileId: Int = 0
        var activeUniqueId: String = tempId

        startTransferService()
        transferRepository.addTransfer(
            fileId = 0,
            remoteUniqueId = tempId,
            fileName = localFile.name,
            isDownload = false,
            totalSize = fileLength,
            isCompleted = false,
            status = TransferRepository.Status.UPLOADING,
            localPath = if (isSecure) null else localFile.absolutePath
        )

        try {
            kotlinx.coroutines.currentCoroutineContext().let { ctx ->
                if (!ctx[kotlinx.coroutines.Job]!!.isActive) throw kotlinx.coroutines.CancellationException()
            }

            var finalPath = localFile.absolutePath
            var finalCaption = captionStr
            if (isSecure) {
                val encDir = File(context.cacheDir, "enc_${System.nanoTime()}").apply { mkdirs() }
                tempEncFile = File(encDir, com.awd.teledrive.core.utils.SafeFileName.of(localFile.name))
                driveKeyRing.encryptFile(localFile, tempEncFile!!) { }
                finalPath = tempEncFile!!.absolutePath
                finalCaption = "$captionStr [ENC]"
            } else if (fileLength == 0L) {
                val emptyDir = File(context.cacheDir, "empty_${System.nanoTime()}").apply { mkdirs() }
                tempEncFile = File(emptyDir, com.awd.teledrive.core.utils.SafeFileName.of(localFile.name)).apply {
                    writeBytes(byteArrayOf(0))
                    setLastModified(origTs)
                }
                finalPath = tempEncFile!!.absolutePath
                finalCaption = SplitCaption.appendEmptyZeroTag(finalCaption)
            }

            val mimeType = FileUtils.getMimeType(localFile.name)
            val generatedThumbInfo = if (!isSecure && fileLength > 0L && (mimeType.startsWith("image/") || mimeType.startsWith("video/"))) {
                generatePreviewThumbnail(localFile.absolutePath, mimeType)
            } else null
            val tdInputThumb = generatedThumbInfo?.let { (thumbPath, w, h) ->
                TdApi.InputThumbnail(TdApi.InputFileLocal(thumbPath), w, h)
            }
            val formattedCaption = TdApi.FormattedText(finalCaption, emptyArray())
            val inputContent = TdApi.InputMessageDocument(TdApi.InputFileLocal(finalPath), tdInputThumb, true, formattedCaption)

            val sendRes = sendTdSuspend(TdApi.SendMessage(resolvedChatId, null, null, null, null, inputContent))
            if (sendRes !is TdApi.Message) {
                transferRepository.removeTransfer(tempId)
                return null
            }

            tempMsgId = sendRes.id
            val tdFile = (sendRes.content as? TdApi.MessageDocument)?.document?.document
            tdFileId = tdFile?.id ?: 0
            activeSyncUploads[tempId] = SendKey(syncSlot, resolvedChatId, tempMsgId) to tdFileId

            saveLocalFileOriginalTime(tempMsgId, resolvedChatId, origTs)
            saveLocalFileRename(tempMsgId, resolvedChatId, localFile.name)
            saveLocalFileVirtualParent(tempMsgId, resolvedChatId, resolvedVfId)

            // Set handledByCaller = true so we don't spam 100+ redundant text messages during batch sync
            pendingSendMetaMap[SendKey(syncSlot, resolvedChatId, tempMsgId)] = PendingSendMeta(
                fileName = localFile.name,
                virtualFolderId = resolvedVfId,
                isEncrypted = isSecure,
                thumbnailPath = generatedThumbInfo?.first,
                localPath = if (isSecure) null else localFile.absolutePath,
                handledByCaller = true,
                originalTimestamp = origTs
            )

            if (tdFile != null) {
                val realUniqueId = tdFile.remote.uniqueId.ifEmpty { tempId }
                activeUniqueId = realUniqueId
                transferRepository.updateTransferBindingSync(tempId, realUniqueId, tdFile.id, finalPath)
            }

            // Wait for TDLib to complete message send with live progress & stall protection
            val msgDeferred: kotlinx.coroutines.CompletableDeferred<TdApi.Message?> =
                if (sendRes.sendingState != null) {
                    completedMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))?.let { kotlinx.coroutines.CompletableDeferred<TdApi.Message?>(it) }
                        ?: pendingMessageSends.getOrPut(SendKey(syncSlot, resolvedChatId, tempMsgId)) { kotlinx.coroutines.CompletableDeferred<TdApi.Message?>() }
                } else {
                    kotlinx.coroutines.CompletableDeferred<TdApi.Message?>(sendRes)
                }

            var finalMsg: TdApi.Message? = null
            var lastProgressChangeMs = System.currentTimeMillis()
            var lastObservedBytes = -1L
            val startWaitMs = System.currentTimeMillis()

            while (!msgDeferred.isCompleted) {
                val doneEarly = completedMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))
                if (doneEarly != null) {
                    msgDeferred.complete(doneEarly)
                    break
                }
                if (failedMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId)) == true) {
                    msgDeferred.complete(null)
                    break
                }

                // Report live byte progress
                if (tdFileId != 0) {
                    val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                    val (upBytes, totalBytes) = liveFileUploadBytes[activeSlot to tdFileId] ?: (0L to fileLength)
                    val denom = if (totalBytes > 0L) totalBytes else fileLength
                    if (upBytes > lastObservedBytes) {
                        lastObservedBytes = upBytes
                        lastProgressChangeMs = System.currentTimeMillis()
                    }
                    if (denom > 0L) {
                        val frac = (upBytes.toFloat() / denom.toFloat()).coerceIn(0f, 0.99f)
                        onProgress?.invoke(frac)
                    }
                }

                val finishedInStep = withTimeoutOrNull(1200L) {
                    msgDeferred.await()
                }
                if (finishedInStep != null || msgDeferred.isCompleted) {
                    break
                }

                // Every ~3.6s, verify message state directly from TDLib in case update event was already processed
                val elapsedMs = System.currentTimeMillis() - startWaitMs
                if (elapsedMs > 3000L) {
                    val checkMsg = sendTdSuspend(TdApi.GetMessage(resolvedChatId, tempMsgId))
                    if (checkMsg is TdApi.Message) {
                        when (checkMsg.sendingState) {
                            null -> {
                                msgDeferred.complete(checkMsg)
                                break
                            }
                            is TdApi.MessageSendingStateFailed -> {
                                msgDeferred.complete(null)
                                break
                            }
                        }
                    } else if (checkMsg is TdApi.Error) {
                        // Message with tempMsgId no longer exists; check if UpdateMessageSendSucceeded already completed
                        val completed = completedMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))
                        if (completed != null) {
                            msgDeferred.complete(completed)
                            break
                        } else if (elapsedMs > 8000L) {
                            // Check if file already landed in DAO under resolvedVfId
                            val landed = driveDao.getAllItemsSync().firstOrNull {
                                !it.isFolder &&
                                    it.parentChatId == resolvedChatId &&
                                    it.name == localFile.name &&
                                    it.size == fileLength
                            }
                            if (landed != null) {
                                activeSyncUploads.remove(tempId)
                                transferRepository.updateTransferManual(activeUniqueId, 1.0f, TransferRepository.Status.COMPLETED)
                                onProgress?.invoke(1.0f)
                                return landed.id
                            }
                            msgDeferred.complete(null)
                            break
                        }
                    }
                }

                // Stall guard: if zero upload progress for over 120 seconds, abort this file so queue never hangs
                if (System.currentTimeMillis() - lastProgressChangeMs > 120_000L) {
                    Log.w("DriveRepo", "Upload stalled for >120s on ${localFile.name}, aborting item")
                    telegramClient.send(TdApi.DeleteMessages(resolvedChatId, longArrayOf(tempMsgId), true)) {}
                    if (tdFileId != 0) {
                        telegramClient.send(TdApi.CancelPreliminaryUploadFile(tdFileId)) {}
                    }
                    msgDeferred.complete(null)
                    break
                }
            }

            finalMsg = if (msgDeferred.isCompleted) msgDeferred.getCompleted() else null
            activeSyncUploads.remove(tempId)
            val endSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            if (tdFileId != 0) liveFileUploadBytes.remove(endSlot to tdFileId)

            if (finalMsg != null) {
                saveLocalFileMetadataBatch(finalMsg.id, finalMsg.chatId, localFile.name, resolvedVfId, origTs)

                synchronized(manifestLock) {
                    val updatedMappings = currentManifest.fileMappings.toMutableMap()
                    updatedMappings.remove(tempMsgId.toString())
                    updatedMappings[finalMsg.id.toString()] = resolvedVfId
                    currentManifest = currentManifest.copy(
                        fileMappings = updatedMappings,
                        updatedAt = System.currentTimeMillis() / 1000
                    )
                }
                scheduleSaveLocalManifest()

                val mapped = mapMessageToEntity(finalMsg.chatId, finalMsg)
                if (mapped != null) {
                    driveDao.insertItemsPreservingStarred(
                        listOf(
                            mapped.copy(
                                name = localFile.name,
                                size = fileLength,
                                virtualParentId = resolvedVfId,
                                isEncrypted = isSecure,
                                createdAt = origTs,
                                localPath = if (isSecure) null else localFile.absolutePath,
                                thumbnailPath = mapped.thumbnailPath ?: generatedThumbInfo?.first
                            )
                        )
                    )
                }
                onProgress?.invoke(1.0f)
                transferRepository.updateTransferManual(activeUniqueId, 1.0f, TransferRepository.Status.COMPLETED)
                if (activeUniqueId != tempId) {
                    transferRepository.removeTransfer(tempId)
                }
                return finalMsg.id
            } else {
                transferRepository.removeTransfer(activeUniqueId)
                if (activeUniqueId != tempId) transferRepository.removeTransfer(tempId)
                return null
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Immediate TDLib abort when user cancels sync!
            activeSyncUploads.remove(tempId)
            val cancelSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            if (tdFileId != 0) liveFileUploadBytes.remove(cancelSlot to tdFileId)
            if (tempMsgId != 0L) {
                pendingSendMetaMap.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))
                pendingMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))?.cancel()
                completedMessageSends.remove(SendKey(syncSlot, resolvedChatId, tempMsgId))
                telegramClient.send(TdApi.DeleteMessages(resolvedChatId, longArrayOf(tempMsgId), true)) {}
                scope.launch {
                    try {
                        driveDao.deleteItemCompletely(tempMsgId, resolvedChatId)
                    } catch (_: Exception) {}
                }
            }
            if (tdFileId != 0) {
                telegramClient.send(TdApi.CancelPreliminaryUploadFile(tdFileId)) {}
            }
            transferRepository.removeTransfer(activeUniqueId)
            if (activeUniqueId != tempId) transferRepository.removeTransfer(tempId)
            throw ce
        } catch (e: Exception) {
            Log.e("DriveRepo", "Sync upload failed for ${localFile.name}: ${e.message}")
            activeSyncUploads.remove(tempId)
            val errSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            if (tdFileId != 0) liveFileUploadBytes.remove(errSlot to tdFileId)
            transferRepository.removeTransfer(activeUniqueId)
            if (activeUniqueId != tempId) transferRepository.removeTransfer(tempId)
            return null
        } finally {
            tempEncFile?.let {
                try {
                    it.delete()
                    it.parentFile?.delete()
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun downloadFileForSyncSuspend(
        fileEntity: DriveItemEntity,
        destLocalFile: File,
        onProgress: ((Float) -> Unit)? = null
    ): Boolean {
        val rootChat = ensureReadyChatIdSuspend()
        val chatId = if (fileEntity.parentChatId == 0L) rootChat else fileEntity.parentChatId
        if (chatId == 0L) return false

        val msgObj = sendTdSuspend(TdApi.GetMessage(chatId, fileEntity.id)) as? TdApi.Message ?: return false
        val tdFile = when (val content = msgObj.content) {
            is TdApi.MessageDocument -> content.document.document
            is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
            is TdApi.MessageVideo -> content.video.video
            is TdApi.MessageAudio -> content.audio.audio
            else -> null
        } ?: return false

        val isEmptyZero = !fileEntity.isEncrypted && (
            SplitCaption.isEmptyZeroCaption(messageCaptionText(msgObj)) ||
                (fileEntity.size == 0L && tdFile.expectedSize <= 1L && tdFile.size <= 1L)
            )
        if (isEmptyZero) {
            return try {
                destLocalFile.parentFile?.mkdirs()
                destLocalFile.writeBytes(ByteArray(0))
                FileUtils.restoreOriginalTimestampAndScan(context, destLocalFile, fileEntity.createdAt)
                onProgress?.invoke(1.0f)
                true
            } catch (e: Exception) {
                Log.e("DriveRepo", "Failed to write empty sync download: ${e.message}")
                false
            }
        }

        var downloadedCachePath = tdFile.local.path
        val fileId = tdFile.id
        if (!tdFile.local.isDownloadingCompleted || downloadedCachePath.isEmpty() || !File(downloadedCachePath).exists()) {
            activeSyncDownloadFileIds.add(fileId)
            userRequestedFileIds.add(fileId)
            try {
                // Start non-blocking download and monitor progress so cancellation is immediate
                sendTdSuspend(TdApi.DownloadFile(fileId, 16, 0, 0, false))
                var lastProgressMs = System.currentTimeMillis()
                var lastBytes = -1L
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().let { ctx ->
                        if (!ctx[kotlinx.coroutines.Job]!!.isActive) throw kotlinx.coroutines.CancellationException()
                    }
                    val fObj = sendTdSuspend(TdApi.GetFile(fileId)) as? TdApi.File ?: break
                    if (fObj.local.isDownloadingCompleted && fObj.local.path.isNotEmpty() && File(fObj.local.path).exists()) {
                        downloadedCachePath = fObj.local.path
                        driveDao.updateLocalPathByUniqueId(fObj.remote.uniqueId, downloadedCachePath)
                        onProgress?.invoke(1.0f)
                        break
                    }
                    val dlBytes = fObj.local.downloadedSize
                    val total = maxOf(fObj.expectedSize, fObj.size, fileEntity.size)
                    if (dlBytes > lastBytes) {
                        lastBytes = dlBytes
                        lastProgressMs = System.currentTimeMillis()
                    }
                    if (total > 0L) {
                        onProgress?.invoke((dlBytes.toFloat() / total.toFloat()).coerceIn(0f, 0.99f))
                    }
                    if (!fObj.local.isDownloadingActive && !fObj.local.isDownloadingCompleted) {
                        // Re-trigger once if needed, or break if stalled
                        if (System.currentTimeMillis() - lastProgressMs > 15_000L) break
                        sendTdSuspend(TdApi.DownloadFile(fileId, 16, 0, 0, false))
                    }
                    if (System.currentTimeMillis() - lastProgressMs > 120_000L) {
                        telegramClient.send(TdApi.CancelDownloadFile(fileId, false)) {}
                        break
                    }
                    kotlinx.coroutines.delay(400L)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                telegramClient.send(TdApi.CancelDownloadFile(fileId, false)) {}
                throw ce
            } finally {
                activeSyncDownloadFileIds.remove(fileId)
                val dlSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                liveFileDownloadBytes.remove(dlSlot to fileId)
            }
        }

        if (downloadedCachePath.isEmpty()) return false
        val srcFile = File(downloadedCachePath)
        if (!srcFile.exists()) return false

        return try {
            destLocalFile.parentFile?.mkdirs()
            if (fileEntity.isEncrypted) {
                driveKeyRing.decryptFile(srcFile, destLocalFile) { }
            } else {
                srcFile.copyTo(destLocalFile, overwrite = true)
            }
            // Restore exact original creation/capture timestamp on local filesystem & MediaStore!
            FileUtils.restoreOriginalTimestampAndScan(context, destLocalFile, fileEntity.createdAt)
            onProgress?.invoke(1.0f)
            true
        } catch (e: Exception) {
            Log.e("DriveRepo", "Sync download copy failed: ${e.message}")
            false
        }
    }

    suspend fun deleteRemoteFileForSyncSuspend(messageId: Long, chatId: Long) {
        val rootChat = ensureReadyChatIdSuspend()
        val effectiveChat = if (chatId == 0L) rootChat else chatId
        if (effectiveChat == 0L) return

        sendTdSuspend(TdApi.DeleteMessages(effectiveChat, longArrayOf(messageId), true))
        driveDao.deleteItemCompletely(messageId, effectiveChat)

        var metaIdToDelete: Long? = null
        synchronized(manifestLock) {
            val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
            val updatedFileMappings = currentManifest.fileMappings.toMutableMap()
            val updatedTrashedFiles = currentManifest.trashedFileIds.toMutableMap()
            metaIdToDelete = updatedFileMetaIds.remove(messageId.toString())
            updatedFileMappings.remove(messageId.toString())
            updatedTrashedFiles.remove("${effectiveChat}_$messageId")
            updatedTrashedFiles.remove(messageId.toString())
            currentManifest = currentManifest.copy(
                fileMetadataIds = updatedFileMetaIds,
                fileMappings = updatedFileMappings,
                trashedFileIds = updatedTrashedFiles,
                updatedAt = System.currentTimeMillis() / 1000
            )
            saveLocalManifest()
        }
        if (metaIdToDelete != null && metaIdToDelete != 0L && rootChat != 0L) {
            sendTdSuspend(TdApi.DeleteMessages(rootChat, longArrayOf(metaIdToDelete!!), true))
        }
        saveCloudManifest()
    }
}
