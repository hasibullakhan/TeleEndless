package com.awd.teledrive.data.repository

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.awd.teledrive.R
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.TransferDao
import com.awd.teledrive.data.local.TransferEntity
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TransferRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val secureSettings: SecureSettings,
    private val transferDao: TransferDao,
    private val driveDao: DriveDao,
    private val accountDatabaseManager: com.awd.teledrive.di.AccountDatabaseManager,
    @param:ApplicationContext private val context: Context,
) {
    object Status {
        const val QUEUED = "Queued"
        const val DOWNLOADING = "Downloading"
        const val UPLOADING = "Uploading"
        const val COMPLETED = "Completed"
        const val FAILED = "Failed"
        const val CANCELLED = "Cancelled"
    }

    private data class PendingTransfer(
        val remoteUniqueId: String,
        val isDownload: Boolean,
        val block: suspend () -> Unit,
        /** Called once when the work is taken out of the queue without ever running (cancel, cancel all, duplicate). */
        val onDropped: (() -> Unit)? = null
    )

    private val queueLock = Any()
    private val uploadScheduler = UploadLaneScheduler()
    private val pendingUploads = linkedMapOf<String, PendingTransfer>()
    private val laneWaiters = linkedMapOf<String, CompletableDeferred<Boolean>>()
    /** Keys currently running inside [withUploadLane]; released only by withUploadLane's NonCancellable finally. */
    private val activeLaneHolders = mutableSetOf<String>()
    private val downloadQueue = linkedMapOf<String, PendingTransfer>()
    private var activeDownloadId: String? = null
    private val completionDeferreds = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val idMigrationMap = mutableMapOf<String, String>()
    /** Retains temporary->canonical key renames until all transfers go idle so batch UI never double-counts completed files during handover. */
    private val sessionMigrationAliases = mutableMapOf<String, String>()
    private val lastUpdateMap = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastProgressMap = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val uploadProgressListeners = java.util.concurrent.ConcurrentHashMap<String, (Float) -> Unit>()
    /** Owning account slot per preview key and transfer key so per-DB fileIds never mix across accounts (A1). */
    private val previewSlots = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val transferSlots = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val transferStartTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Dedicated upload start-wall-clock map NOT wiped by releaseUpload() so dur_ms/mbps are always truthful (T-UPLOAD-02). */
    private val uploadStartTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val firstByteLoggedKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val transferSelectionOrders = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val recordedUploadDiagKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val dbMutex = Mutex()

    fun selectionOrderFor(key: String): Long {
        transferSelectionOrders[key]?.let { return it }
        val chain = synchronized(queueLock) { idChainLocked(key) }
        for (k in chain) {
            transferSelectionOrders[k]?.let { return it }
        }
        return Long.MAX_VALUE
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _cancelAllEvents = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val cancelAllEvents: kotlinx.coroutines.flow.SharedFlow<Unit> = _cancelAllEvents.asSharedFlow()

    private val _cancelAllUploadsEvents = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val cancelAllUploadsEvents: kotlinx.coroutines.flow.SharedFlow<Unit> = _cancelAllUploadsEvents.asSharedFlow()

    private val _cancelTransferEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 32)
    val cancelTransferEvents: kotlinx.coroutines.flow.SharedFlow<String> = _cancelTransferEvents.asSharedFlow()

    /**
     * Long jobs (a big file uploaded in parts) that must keep the transfer service running even
     * between two parts, when no single transfer is active. Key = job id, value = notification text.
     */
    private val _keepAlive = MutableStateFlow<Map<String, String>>(emptyMap())
    val keepAlive: StateFlow<Map<String, String>> = _keepAlive.asStateFlow()

    fun holdService(key: String, text: String) {
        _keepAlive.value = _keepAlive.value + (key to text)
    }

    fun releaseService(key: String) {
        _keepAlive.value = _keepAlive.value - key
    }

    val operationProgressStore = OperationProgressStore(scope)

    enum class BackgroundOpKind { MOVE, COPY, VAULT_MOVE }

    data class BackgroundOpProgress(
        val opId: String,
        val slot: String,
        val kind: BackgroundOpKind,
        val destLabel: String = "",
        val completed: Int,
        val total: Int,
        val waitingForNetwork: Boolean = false,
        val waitingFloodSec: Int = 0,
        val waitingCoolDownSec: Int = 0,
        val waitingTelegramPacing: Boolean = false,
        val startedAtMs: Long = System.currentTimeMillis(),
        val currentFileName: String = "",
        val skippedCount: Int = 0,
        val itemsPerSec: Float = 0f,
        val etaSeconds: Int = -1,
        val failedCount: Int = 0,
        val cancelledCount: Int = 0,
        val completedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val percentageOverride: Int? = null,
        val progressFractionOverride: Float? = null,
        val isIndeterminate: Boolean = false,
        val phase: OperationPhase = OperationPhase.RUNNING,
        val preparingScannedCount: Int = 0
    ) {
        val isTerminal: Boolean get() = phase.isTerminal

        val percentage: Int
            get() = when {
                percentageOverride != null -> percentageOverride.coerceIn(0, 100)
                isIndeterminate -> 0
                total > 0 -> OperationProgressStore.floorCountPercent(completed, total).coerceIn(0, if (isTerminal) 100 else 99)
                else -> 0
            }

        val progressFraction: Float
            get() = when {
                progressFractionOverride != null -> progressFractionOverride.coerceIn(0f, 1f)
                isIndeterminate -> 0f
                total > 0 -> (completed.toFloat() / total.toFloat()).coerceIn(0f, if (isTerminal) 1f else 0.99f)
                else -> 0f
            }
    }

    data class BackgroundOpCompletion(
        val opId: String,
        val kind: BackgroundOpKind,
        val completed: Int,
        val skipped: Int = 0,
        val destLabel: String = "",
        val skipReasons: Map<String, Int> = emptyMap()
    )

    private val _backgroundOps = MutableStateFlow<Map<String, BackgroundOpProgress>>(emptyMap())
    val backgroundOps: StateFlow<Map<String, BackgroundOpProgress>> = _backgroundOps.asStateFlow()
    private val bgOpExpiryJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    private val _cancelBackgroundOpEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 16)
    val cancelBackgroundOpEvents: kotlinx.coroutines.flow.SharedFlow<String> = _cancelBackgroundOpEvents.asSharedFlow()

    private val _backgroundOpCompletedEvents = kotlinx.coroutines.flow.MutableSharedFlow<BackgroundOpCompletion>(extraBufferCapacity = 16)
    val backgroundOpCompletedEvents: kotlinx.coroutines.flow.SharedFlow<BackgroundOpCompletion> = _backgroundOpCompletedEvents.asSharedFlow()

    fun updateBackgroundOp(op: BackgroundOpProgress) {
        if (!op.isTerminal) {
            bgOpExpiryJobs.remove(op.opId)?.cancel()
        }
        _backgroundOps.value = _backgroundOps.value + (op.opId to op)
    }

    /**
     * Publishes a terminal Copy/Move card for [delayMs] (Q4 = 2.5s) and removes it automatically.
     * Resumable paused jobs live separately in `pausedMoves` and are unaffected.
     */
    fun finishBackgroundOpWithShortDisplay(
        terminalOp: BackgroundOpProgress,
        delayMs: Long = OperationProgressStore.DEFAULT_TERMINAL_DISPLAY_MS
    ) {
        bgOpExpiryJobs.remove(terminalOp.opId)?.cancel()
        _backgroundOps.value = _backgroundOps.value + (terminalOp.opId to terminalOp)
        val token = terminalOp
        bgOpExpiryJobs[terminalOp.opId] = scope.launch {
            if (delayMs > 0L) {
                kotlinx.coroutines.delay(delayMs)
            }
            if (_backgroundOps.value[terminalOp.opId] == token) {
                _backgroundOps.value = _backgroundOps.value - terminalOp.opId
            }
            bgOpExpiryJobs.remove(terminalOp.opId)
        }
    }

    fun removeBackgroundOp(opId: String) {
        bgOpExpiryJobs.remove(opId)?.cancel()
        if (_backgroundOps.value.containsKey(opId)) {
            _backgroundOps.value = _backgroundOps.value - opId
        }
    }

    fun cancelBackgroundOp(opId: String) {
        _cancelBackgroundOpEvents.tryEmit(opId)
    }

    fun emitBackgroundOpCompleted(completion: BackgroundOpCompletion) {
        _backgroundOpCompletedEvents.tryEmit(completion)
    }

    /** True when "cancel all" (or "cancel all uploads") was pressed after [sinceMs]. */
    fun cancelAllPressedSince(sinceMs: Long): Boolean = cancelAllAt >= sinceMs || cancelAllUploadsAt >= sinceMs

    /** Snapshot of temporary-id -> canonical-id renames so UI batch summaries never double-count migrated transfers. */
    fun migrationAliasesSnapshot(): Map<String, String> = synchronized(queueLock) {
        HashMap<String, String>(sessionMigrationAliases.size + idMigrationMap.size).apply {
            putAll(sessionMigrationAliases)
            putAll(idMigrationMap)
        }
    }

    private data class LiveProgressTick(
        val progress: Float,
        val downloadedSize: Long,
        val status: String
    )

    // In-memory lookup index + live progress overlay so high-frequency TDLib UpdateFile packets
    // never hammer SQLite or trigger 300-row table re-reads on every network chunk.
    // Every lookup map is scoped by owning account slot (B14) so two accounts sharing the same
    // remoteUniqueId never cross-pollinate progress or completion.
    private val inMemoryTransfers = java.util.concurrent.ConcurrentHashMap<String, TransferEntity>()
    private val keyBySlotLocalPath = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, String>()
    private val keyBySlotUniqueId = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, String>()
    private val keyBySlotFileId = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, String>()
    private val lastDbPersistMap = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Float>>()
    private val _liveProgressOverlay = MutableStateFlow<Map<String, LiveProgressTick>>(emptyMap())
    /**
     * Vault-parity in-memory state store for ALL uploads (T-UPLOAD-02).
     * Uploads NEVER touch Room SQLite or [dbMutex], eliminating the 56s DB lock stall and 3.26s/row
     * one-by-one cancel loop while keeping Downloads 100% unchanged on [transferDao].
     */
    private val _inMemoryUploads = MutableStateFlow<Map<String, TransferEntity>>(emptyMap())

    private fun recordUploadStartTime(key: String, startMs: Long) {
        if (uploadStartTimes.size > 4096) {
            uploadStartTimes.clear()
        }
        uploadStartTimes.putIfAbsent(key, startMs)
        transferStartTimes.putIfAbsent(key, startMs)
    }

    private fun consumeUploadStartTime(vararg keys: String, fallbackMs: Long = System.currentTimeMillis()): Long {
        for (k in keys) {
            if (k.isBlank()) continue
            uploadStartTimes.remove(k)?.let { return it }
            transferStartTimes.remove(k)?.let { return it }
        }
        return fallbackMs
    }

    private fun peekUploadStartTime(vararg keys: String): Long? {
        for (k in keys) {
            if (k.isBlank()) continue
            uploadStartTimes[k]?.let { return it }
            transferStartTimes[k]?.let { return it }
        }
        return null
    }

    private fun upsertInMemoryUpload(entity: TransferEntity, slot: String) {
        val normSlot = slot.ifBlank { "default" }
        _inMemoryUploads.update { cur -> cur + (entity.remoteUniqueId to entity) }
        if (isTerminalStatus(entity.status)) {
            removeTransferFromMemory(entity.remoteUniqueId)
        } else {
            indexTransferInMemory(entity, normSlot)
        }
    }

    private fun migrateInMemoryUpload(
        oldId: String,
        newUniqueId: String,
        newFileId: Int,
        localPath: String? = null
    ): Boolean {
        val existing = _inMemoryUploads.value[oldId] ?: return false
        if (oldId == newUniqueId && (localPath == null || localPath == existing.localPath) && (newFileId == 0 || newFileId == existing.fileId)) {
            return true
        }
        val ownerSlot = transferSlots[newUniqueId] ?: transferSlots[oldId]
            ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        synchronized(queueLock) {
            if (oldId != newUniqueId) {
                idMigrationMap[oldId] = newUniqueId
                sessionMigrationAliases[oldId] = newUniqueId
                transferSlots[oldId]?.let { transferSlots[newUniqueId] = it }
                transferStartTimes[oldId]?.let { transferStartTimes[newUniqueId] = it }
                uploadStartTimes[oldId]?.let { uploadStartTimes[newUniqueId] = it }
                transferSelectionOrders[oldId]?.let { transferSelectionOrders[newUniqueId] = it }
                uploadProgressListeners[oldId]?.let { uploadProgressListeners[newUniqueId] = it }
                uploadScheduler.rename(oldId, newUniqueId)
                pendingUploads.remove(oldId)?.let { pendingUploads[newUniqueId] = it.copy(remoteUniqueId = newUniqueId) }
                laneWaiters.remove(oldId)?.let { laneWaiters[newUniqueId] = it }
            }
            completionDeferreds[oldId]?.let {
                completionDeferreds[newUniqueId] = it
                completionDeferreds.remove(oldId)
            }
        }
        val updated = existing.copy(
            remoteUniqueId = newUniqueId,
            fileId = if (newFileId != 0) newFileId else existing.fileId,
            localPath = localPath ?: existing.localPath
        )
        _inMemoryUploads.update { cur ->
            val next = LinkedHashMap<String, TransferEntity>(cur.size + 1)
            for ((k, v) in cur) {
                if (k == oldId && oldId != newUniqueId) continue
                next[k] = v
            }
            next[newUniqueId] = updated
            next
        }
        if (oldId != newUniqueId) {
            removeTransferFromMemory(oldId)
        }
        if (!isTerminalStatus(updated.status)) {
            indexTransferInMemory(updated, ownerSlot)
        }
        return true
    }

    private fun indexTransferInMemory(entity: TransferEntity, slot: String) {
        val normSlot = slot.ifBlank { "default" }
        transferSlots.putIfAbsent(entity.remoteUniqueId, normSlot)
        inMemoryTransfers[entity.remoteUniqueId] = entity
        keyBySlotUniqueId[normSlot to entity.remoteUniqueId] = entity.remoteUniqueId
        entity.localPath?.takeIf { it.isNotEmpty() }?.let { keyBySlotLocalPath[normSlot to it] = entity.remoteUniqueId }
        if (entity.fileId != 0) {
            keyBySlotFileId[normSlot to entity.fileId] = entity.remoteUniqueId
        }
    }

    private fun removeTransferFromMemory(key: String) {
        inMemoryTransfers.remove(key)
        keyBySlotLocalPath.entries.removeIf { it.value == key }
        keyBySlotUniqueId.entries.removeIf { it.value == key }
        keyBySlotFileId.entries.removeIf { it.value == key }
        lastDbPersistMap.remove(key)
        if (_liveProgressOverlay.value.containsKey(key)) {
            _liveProgressOverlay.update { it - key }
        }
    }

    private fun clearTransfersFromMemory() {
        inMemoryTransfers.clear()
        keyBySlotLocalPath.clear()
        keyBySlotUniqueId.clear()
        keyBySlotFileId.clear()
        lastDbPersistMap.clear()
        if (_liveProgressOverlay.value.isNotEmpty()) {
            _liveProgressOverlay.value = emptyMap()
        }
    }

    // In-memory preview transfer state so opening files in PreviewScreen never triggers phantom notification bar downloads
    private val _previewTransfers = MutableStateFlow<Map<String, TransferInfo>>(emptyMap())
    val previewTransfers: StateFlow<Map<String, TransferInfo>> = _previewTransfers.asStateFlow()

    val transfers = kotlinx.coroutines.flow.combine(
        transferDao.getAllTransfersFlow(),
        _inMemoryUploads,
        _liveProgressOverlay
    ) { dbEntities, memUploads, overlay ->
        val combined = LinkedHashMap<String, TransferInfo>(dbEntities.size + memUploads.size)
        for (entity in dbEntities) {
            if (!entity.isDownload) continue
            val tick = if (!isTerminalStatus(entity.status)) overlay[entity.remoteUniqueId] else null
            combined[entity.remoteUniqueId] = TransferInfo(
                fileId = entity.fileId,
                remoteUniqueId = entity.remoteUniqueId,
                fileName = entity.fileName,
                progress = tick?.progress ?: entity.progress,
                isDownload = true,
                status = tick?.status ?: entity.status,
                totalSize = entity.totalSize,
                downloadedSize = tick?.downloadedSize ?: entity.downloadedSize,
                localPath = entity.localPath
            )
        }
        for ((key, entity) in memUploads) {
            val tick = if (!isTerminalStatus(entity.status)) overlay[key] else null
            combined[key] = TransferInfo(
                fileId = entity.fileId,
                remoteUniqueId = entity.remoteUniqueId,
                fileName = entity.fileName,
                progress = tick?.progress ?: entity.progress,
                isDownload = false,
                status = tick?.status ?: entity.status,
                totalSize = entity.totalSize,
                downloadedSize = tick?.downloadedSize ?: entity.downloadedSize,
                localPath = entity.localPath
            )
        }
        combined
    }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val serviceUploadBatchTracker = TransferBatchSessionTracker(isDownload = false)
    private val serviceDownloadBatchTracker = TransferBatchSessionTracker(isDownload = true)

    /**
     * Unified session-scoped Upload summary (strict byte-size %, exact sequential 1→2→3 count,
     * never counting stale historical COMPLETED rows from earlier batches — F9 fix).
     */
    val sessionUploadSummary: StateFlow<TransferBatchSummary?> = transfers
        .map { map ->
            val aliases = migrationAliasesSnapshot()
            val items = map.entries.mapNotNull { (mapKey, info) ->
                if (info.isDownload) return@mapNotNull null
                BatchTrackableItem(
                    key = info.remoteUniqueId.ifBlank { mapKey },
                    fileName = info.fileName,
                    totalBytes = info.totalSize.coerceAtLeast(0L),
                    doneBytes = info.downloadedSize.coerceAtLeast(0L),
                    progress = info.progress.coerceIn(0f, 1f),
                    state = classifyTransferStatus(info.status)
                )
            }
            serviceUploadBatchTracker.update(items, aliases)
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * Unified session-scoped Download summary (strict byte-size %, exact sequential 1→2→3 count,
     * never counting stale historical COMPLETED rows from earlier batches — F9 fix).
     */
    val sessionDownloadSummary: StateFlow<TransferBatchSummary?> = transfers
        .map { map ->
            val aliases = migrationAliasesSnapshot()
            val items = map.entries.mapNotNull { (mapKey, info) ->
                if (!info.isDownload) return@mapNotNull null
                BatchTrackableItem(
                    key = info.remoteUniqueId.ifBlank { mapKey },
                    fileName = info.fileName,
                    totalBytes = info.totalSize.coerceAtLeast(0L),
                    doneBytes = info.downloadedSize.coerceAtLeast(0L),
                    progress = info.progress.coerceIn(0f, 1f),
                    state = classifyTransferStatus(info.status)
                )
            }
            serviceDownloadBatchTracker.update(items, aliases)
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            // Clean up any stale/orphaned transfers from previous app sessions on startup
            dbMutex.withLock {
                try {
                    transferDao.clearAll()
                } catch (e: Exception) {
                    Log.e("TransferRepo", "Failed to clear stale transfers on startup: ${e.message}")
                }
            }

            telegramClient.allSlotFileUpdates
                .buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                .collect { (rawSlot, update) ->
                val slot = rawSlot.ifBlank { "default" }
                val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                val file = update.file
                val uniqueId = file.remote.uniqueId
                val fileId = file.id
                val localPath = file.local.path

                // Gallery Backup uploads run on their own and are shown on the Gallery tab, never as
                // Drive transfers (otherwise their progress could be attached to a Drive upload).
                if (localPath.contains("/${com.awd.teledrive.gallery.GalleryBackupEngine.STAGING_DIR}/")) return@collect

                // 1. Update in-memory preview transfers if applicable (strictly scoped to the owning slot).
                val currentPreviews = _previewTransfers.value
                val previewKey = TransferUpdateMatcher.matchPreviewKey(
                    updateSlot = slot,
                    fileId = fileId,
                    uniqueId = uniqueId,
                    previews = currentPreviews,
                    previewSlots = previewSlots,
                    activeSlot = activeSlot
                )
                if (previewKey != null) {
                    val existingPreview = currentPreviews[previewKey]
                    if (existingPreview != null) {
                        val isDone = file.local.isDownloadingCompleted
                        val total = if (file.expectedSize > 0L) file.expectedSize else existingPreview.totalSize
                        val current = file.local.downloadedSize
                        val prog = if (isDone) 1f else if (total > 0L) (current.toFloat() / total.toFloat()).coerceIn(0f, 0.99f) else 0f
                        val newStatus = if (isDone) Status.COMPLETED else Status.DOWNLOADING
                        if (isDone) {
                            previewSlots.remove(previewKey)
                            _previewTransfers.value = currentPreviews - previewKey
                        } else {
                            _previewTransfers.value = currentPreviews + (previewKey to existingPreview.copy(
                                progress = prog,
                                status = newStatus,
                                totalSize = total,
                                downloadedSize = current,
                                localPath = localPath.takeIf { it.isNotEmpty() }
                            ))
                        }
                    }
                }

                // Fast-path skip: do not lock dbMutex or query Room for background thumbnail downloads when no user transfer exists
                val hasAnyTrackedTransfer = inMemoryTransfers.isNotEmpty() || _inMemoryUploads.value.isNotEmpty() || transfers.value.isNotEmpty() || transferSlots.isNotEmpty() || synchronized(queueLock) {
                    !uploadScheduler.isIdle() || activeDownloadId != null || downloadQueue.isNotEmpty()
                }
                if (!hasAnyTrackedTransfer) return@collect

                // Fast in-memory match first (strictly slot-scoped): skips dbMutex + 3 SQLite SELECTs for 99% of non-tracked TDLib file packets.
                val cachedKey = TransferUpdateMatcher.matchInMemoryTransferKey(
                    updateSlot = slot,
                    localPath = localPath,
                    uniqueId = uniqueId,
                    fileId = fileId,
                    keyBySlotLocalPath = keyBySlotLocalPath,
                    keyBySlotUniqueId = keyBySlotUniqueId,
                    keyBySlotFileId = keyBySlotFileId,
                    inMemoryKeys = inMemoryTransfers.keys,
                    transferSlots = transferSlots,
                    activeSlot = activeSlot
                )
                val cachedEntity = cachedKey?.let { inMemoryTransfers[it] }
                if (cachedEntity != null) {
                    if (isTerminalStatus(cachedEntity.status) || cachedEntity.remoteUniqueId in savingDownloads) return@collect
                    val isDownload = cachedEntity.isDownload
                    val isCompleted = if (isDownload) file.local.isDownloadingCompleted else file.remote.isUploadingCompleted
                    val totalSize = when {
                        cachedEntity.totalSize > 0L -> cachedEntity.totalSize
                        file.expectedSize > 0L -> file.expectedSize
                        file.size > 0L -> file.size
                        else -> 0L
                    }
                    val currentSize = if (isDownload) file.local.downloadedSize else file.remote.uploadedSize
                    val rawProgress = if (totalSize > 0L) (currentSize.toFloat() / totalSize.toFloat()).coerceIn(0f, 1f) else cachedEntity.progress
                    val isEffectivelyCompleted = isDownload && isCompleted
                    val progress = when {
                        isEffectivelyCompleted -> 1.0f
                        else -> maxOf(cachedEntity.progress, rawProgress).coerceAtMost(0.99f)
                    }
                    val status = when {
                        isEffectivelyCompleted -> Status.COMPLETED
                        isDownload && file.local.isDownloadingActive -> Status.DOWNLOADING
                        !isDownload && (file.remote.isUploadingActive || file.remote.uploadedSize > 0L || isCompleted) -> Status.UPLOADING
                        file.local.canBeDownloaded.not() && isDownload && !file.local.isDownloadingCompleted -> Status.FAILED
                        else -> cachedEntity.status
                    }
                    val needsMigration = (uniqueId.isNotEmpty() && cachedEntity.remoteUniqueId != uniqueId) ||
                        (fileId != 0 && cachedEntity.fileId != fileId)
                    val isTerminal = status == Status.COMPLETED || status == Status.FAILED || status == Status.CANCELLED
                    val needsStatusChange = status != cachedEntity.status

                    if (!isDownload) {
                        // T-UPLOAD-02: ALL upload packets are handled 100% in-memory (ZERO dbMutex, ZERO SQLite!).
                        val targetId = if (uniqueId.isNotEmpty() && cachedEntity.remoteUniqueId != uniqueId) uniqueId else cachedEntity.remoteUniqueId
                        if (needsMigration) {
                            migrateInMemoryUpload(
                                oldId = cachedEntity.remoteUniqueId,
                                newUniqueId = targetId,
                                newFileId = fileId,
                                localPath = localPath.takeIf { it.isNotEmpty() }
                            )
                        }
                        if (currentSize > 0L && firstByteLoggedKeys.add(targetId)) {
                            val startMs = peekUploadStartTime(targetId, cachedEntity.remoteUniqueId) ?: System.currentTimeMillis()
                            UploadLifecycleLogger.firstByte(
                                key = targetId,
                                sinceEnqueueMs = System.currentTimeMillis() - startMs,
                                bytes = currentSize
                            )
                        }
                        if (status == Status.UPLOADING) {
                            val listener = uploadProgressListeners[targetId]
                                ?: uploadProgressListeners[cachedEntity.remoteUniqueId]
                            if (listener != null) {
                                runCatching { listener(progress) }
                            }
                        }
                        val now = System.currentTimeMillis()
                        val lastUiTime = lastUpdateMap[targetId] ?: 0L
                        val lastUiProg = lastProgressMap[targetId] ?: -1f
                        if (needsStatusChange || needsMigration || (now - lastUiTime >= 180L && kotlin.math.abs(progress - lastUiProg) >= 0.01f)) {
                            lastUpdateMap[targetId] = now
                            lastProgressMap[targetId] = progress
                            val effectiveUploadedSize = maxOf(currentSize, (progress * totalSize).toLong()).coerceIn(0L, maxOf(totalSize, currentSize))
                            val currentMem = _inMemoryUploads.value[targetId] ?: cachedEntity
                            if (!isTerminalStatus(currentMem.status)) {
                                val updated = currentMem.copy(
                                    remoteUniqueId = targetId,
                                    fileId = if (fileId != 0) fileId else currentMem.fileId,
                                    localPath = localPath.takeIf { it.isNotEmpty() } ?: currentMem.localPath,
                                    progress = progress,
                                    status = status,
                                    downloadedSize = effectiveUploadedSize
                                )
                                upsertInMemoryUpload(updated, slot)
                                _liveProgressOverlay.update { it + (targetId to LiveProgressTick(progress, effectiveUploadedSize, status)) }
                            }
                        }
                        return@collect
                    }

                    // Pure in-progress download packet: update in-memory overlay every ~220ms and only flush SQLite every ~1.5s / 5% jump.
                    if (!isTerminal && !needsMigration && !needsStatusChange) {
                        val now = System.currentTimeMillis()
                        val lastUiTime = lastUpdateMap[cachedEntity.remoteUniqueId] ?: 0L
                        val lastUiProg = lastProgressMap[cachedEntity.remoteUniqueId] ?: -1f
                        if (now - lastUiTime >= 220L && kotlin.math.abs(progress - lastUiProg) >= 0.01f) {
                            lastUpdateMap[cachedEntity.remoteUniqueId] = now
                            lastProgressMap[cachedEntity.remoteUniqueId] = progress
                            val effectiveDownloadedSize = maxOf(currentSize, (progress * totalSize).toLong())
                            inMemoryTransfers[cachedEntity.remoteUniqueId] = cachedEntity.copy(
                                progress = progress,
                                downloadedSize = effectiveDownloadedSize
                            )
                            _liveProgressOverlay.update {
                                it + (cachedEntity.remoteUniqueId to LiveProgressTick(progress, effectiveDownloadedSize, status))
                            }
                            val (lastDbTime, lastDbProg) = lastDbPersistMap[cachedEntity.remoteUniqueId] ?: (0L to -1f)
                            if (now - lastDbTime >= 1_500L && kotlin.math.abs(progress - lastDbProg) >= 0.05f) {
                                lastDbPersistMap[cachedEntity.remoteUniqueId] = now to progress
                                dbMutex.withLock {
                                    val slotTransferDao = accountDatabaseManager.getDatabase(slot).transferDao()
                                    slotTransferDao.updateProgress(cachedEntity.remoteUniqueId, progress, status, effectiveDownloadedSize)
                                }
                            }
                        }
                        return@collect
                    }
                } else {
                    // T-UPLOAD-02: Only hit dbMutex + SQLite if there is an active/queued DOWNLOAD for this slot.
                    // Queued uploads live strictly in _inMemoryUploads and MUST NEVER trigger SQLite queries on every TDLib packet!
                    val hasActiveDownload = inMemoryTransfers.values.any {
                        it.isDownload &&
                            (transferSlots[it.remoteUniqueId]?.ifBlank { activeSlot } ?: activeSlot) == slot &&
                            !isTerminalStatus(it.status)
                    } || synchronized(queueLock) { activeDownloadId != null || downloadQueue.isNotEmpty() }
                    if (!hasActiveDownload) return@collect
                }

                // 2. Update active user-initiated downloads in the owning slot's Room DB atomically
                dbMutex.withLock {
                    val slotDb = accountDatabaseManager.getDatabase(slot)
                    val slotTransferDao = slotDb.transferDao()
                    val slotDriveDao = slotDb.driveDao()

                    // Only the transfer this file really belongs to (by path, unique id or slot-verified file id).
                    val entity = (if (localPath.isNotEmpty()) slotTransferDao.getTransferByLocalPath(localPath) else null)
                        ?: (if (uniqueId.isNotEmpty()) slotTransferDao.getTransferByUniqueId(uniqueId) else null)
                        ?: (if (fileId != 0) slotTransferDao.getTransferByFileId(fileId)?.takeIf { candidate ->
                            TransferUpdateMatcher.canMatchTransferByFileId(
                                updateSlot = slot,
                                transferSlot = transferSlots[candidate.remoteUniqueId],
                                activeSlot = activeSlot
                            )
                        } else null)
                        ?: return@withLock

                    val isDownload = entity.isDownload
                    // 3.15.0: a cancelled or failed upload stays so; late progress of the stopped send
                    // used to turn a cancelled row back into "uploading" (and even "completed").
                    if (isTerminalStatus(entity.status)) return@withLock
                    if (entity.remoteUniqueId in savingDownloads) return@withLock
                    val isCompleted = if (isDownload) file.local.isDownloadingCompleted else file.remote.isUploadingCompleted
                    val totalSize = when {
                        entity.totalSize > 0L -> entity.totalSize
                        file.expectedSize > 0L -> file.expectedSize
                        file.size > 0L -> file.size
                        else -> 0L
                    }

                    val currentSize = if (isDownload) file.local.downloadedSize else file.remote.uploadedSize
                    val rawProgress = if (totalSize > 0L) (currentSize.toFloat() / totalSize.toFloat()).coerceIn(0f, 1f) else entity.progress
                    // 3.15.0: an upload is finished only when Telegram confirms the message (the
                    // uploader writes COMPLETED); "all bytes sent" alone is 99 %. Encrypted uploads
                    // have a bigger file than the row's size, so the size test fired too early.
                    val isEffectivelyCompleted = isDownload && isCompleted
                    val progress = when {
                        isEffectivelyCompleted -> 1.0f
                        else -> maxOf(entity.progress, rawProgress).coerceAtMost(0.99f)
                    }
                    val effectiveDownloadedSize = if (isEffectivelyCompleted) totalSize else maxOf(currentSize, (progress * totalSize).toLong())

                    val status = when {
                        isEffectivelyCompleted -> Status.COMPLETED
                        isDownload && file.local.isDownloadingActive -> Status.DOWNLOADING
                        !isDownload && (file.remote.isUploadingActive || file.remote.uploadedSize > 0L || isCompleted) -> Status.UPLOADING
                        file.local.canBeDownloaded.not() && isDownload && !file.local.isDownloadingCompleted -> Status.FAILED
                        else -> entity.status
                    }

                    // Synchronously migrate ID if TDLib assigned the real remote uniqueId, THEN update progress
                    var targetUniqueId = entity.remoteUniqueId
                    var idMigrated = false
                    if (uniqueId.isNotEmpty() && entity.remoteUniqueId != uniqueId) {
                        migrateUniqueIdLocked(entity.remoteUniqueId, uniqueId, fileId, localPath.takeIf { it.isNotEmpty() }, slotTransferDao)
                        targetUniqueId = uniqueId
                        idMigrated = true
                    } else if (fileId != 0 && entity.fileId != fileId) {
                        slotTransferDao.updateFileId(targetUniqueId, fileId)
                        idMigrated = true
                    }
                    indexTransferInMemory(
                        entity.copy(
                            remoteUniqueId = targetUniqueId,
                            fileId = if (fileId != 0) fileId else entity.fileId,
                            localPath = localPath.takeIf { it.isNotEmpty() } ?: entity.localPath,
                            progress = progress,
                            status = status,
                            downloadedSize = effectiveDownloadedSize
                        ),
                        slot
                    )

                    if (!isDownload && status == Status.UPLOADING) {
                        val listener = uploadProgressListeners[targetUniqueId]
                            ?: uploadProgressListeners[entity.remoteUniqueId]
                        if (listener != null) {
                            runCatching { listener(progress) }
                        }
                    }

                    if (status == Status.COMPLETED && isDownload && localPath.isNotEmpty()) {
                        // Copying the file to Downloads can take long: it runs outside this collector
                        // (3.15.0), which kept every other TDLib update waiting while it copied.
                        savingDownloads += targetUniqueId
                        slotTransferDao.updateProgress(targetUniqueId, 0.99f, Status.DOWNLOADING, effectiveDownloadedSize)
                        val savedId = targetUniqueId
                        val savedName = entity.fileName
                        scope.launch {
                            val ok = try {
                                val driveItem = try {
                                    if (uniqueId.isNotEmpty()) slotDriveDao.getItemByRemoteUniqueIdOrFileId(uniqueId, 0) else null
                                } catch (_: Exception) {
                                    null
                                }
                                val srcFile = File(localPath)
                                val isEmptyZero = driveItem != null && !driveItem.isEncrypted && driveItem.size == 0L && srcFile.length() <= 1L
                                saveToPublicDownloadsFrom(savedName, driveItem?.createdAt?.takeIf { it > 0 }
                                    ?: runCatching { com.awd.teledrive.core.utils.FileUtils.extractOriginalTimestampMillis(srcFile) }.getOrDefault(0L)
                                ) { output ->
                                    if (!isEmptyZero) {
                                        srcFile.inputStream().use { it.copyTo(output) }
                                    }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e("TransferRepo", "Saving download failed", e)
                                false
                            }
                            dbMutex.withLock {
                                savingDownloads -= savedId
                                val finalStatus = if (ok) Status.COMPLETED else Status.FAILED
                                slotTransferDao.updateProgress(savedId, if (ok) 1f else 0.99f, finalStatus, effectiveDownloadedSize)
                                removeTransferFromMemory(savedId)
                                onTransferEndedLocked(uniqueId, entity.remoteUniqueId, savedId, fileId, localPath, finalStatus, true, slotDriveDao)
                            }
                        }
                        return@withLock
                    }

                    val isTerminal = status == Status.COMPLETED || status == Status.FAILED || status == Status.CANCELLED
                    val now = System.currentTimeMillis()
                    val (lastDbTime, lastDbProg) = lastDbPersistMap[targetUniqueId] ?: (0L to -1f)
                    val shouldWriteProgress = isTerminal ||
                        idMigrated ||
                        status != entity.status ||
                        (now - lastDbTime >= 1_500L && kotlin.math.abs(progress - lastDbProg) >= 0.05f)

                    if (shouldWriteProgress) {
                        lastUpdateMap[targetUniqueId] = now
                        lastProgressMap[targetUniqueId] = progress
                        lastDbPersistMap[targetUniqueId] = now to progress
                        slotTransferDao.updateProgress(targetUniqueId, progress, status, effectiveDownloadedSize)
                        if (isTerminal) {
                            removeTransferFromMemory(targetUniqueId)
                        } else {
                            _liveProgressOverlay.value = _liveProgressOverlay.value + (
                                targetUniqueId to LiveProgressTick(progress, effectiveDownloadedSize, status)
                            )
                        }
                    }

                    if (isTerminal) {
                        onTransferEndedLocked(uniqueId, entity.remoteUniqueId, targetUniqueId, fileId, localPath, status, isDownload, slotDriveDao)
                    }
                }
            }
        }
    }

    /** Downloads whose file is being copied to the public folder right now (keyed by transfer id). */
    private val savingDownloads: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Wakes waiters and the queue when a tracked transfer ended. Caller holds [dbMutex]. */
    private fun onTransferEndedLocked(
        uniqueId: String,
        originalId: String,
        targetUniqueId: String,
        fileId: Int,
        localPath: String,
        status: String,
        isDownload: Boolean,
        targetDriveDao: DriveDao = driveDao
    ) {
        lastUpdateMap.remove(targetUniqueId)
        lastProgressMap.remove(targetUniqueId)

        synchronized(queueLock) {
            if (uniqueId.isNotEmpty()) {
                completionDeferreds[uniqueId]?.complete(Unit)
            }
            completionDeferreds[originalId]?.complete(Unit)
            completionDeferreds[targetUniqueId]?.complete(Unit)
            completionDeferreds[fileId.toString()]?.complete(Unit)

            // Prune migration chains and slot bindings for this finished transfer so maps stay bounded.
            val endedIds = HashSet<String>(8).apply {
                if (uniqueId.isNotEmpty()) add(uniqueId)
                add(originalId)
                add(targetUniqueId)
                add(fileId.toString())
                addAll(idChainLocked(originalId))
                addAll(idChainLocked(targetUniqueId))
            }

            if (activeDownloadId in endedIds) {
                activeDownloadId = null
                processDownloadQueueLocked()
            }
            var uploadFreed = false
            for (ended in endedIds) {
                if (uploadScheduler.markFinished(ended)) uploadFreed = true
            }
            if (uploadFreed) {
                processUploadQueueLocked()
            }

            idMigrationMap.entries.removeAll { (k, v) -> k in endedIds || v in endedIds }
            if (uploadScheduler.isIdle() && activeDownloadId == null && downloadQueue.isEmpty()) {
                sessionMigrationAliases.clear()
            }
            endedIds.forEach {
                transferSlots.remove(it)
                uploadProgressListeners.remove(it)
            }
        }

        // Passive diagnostics observation (zero transfer engine change)
        runCatching {
            val outcome = when (status) {
                Status.COMPLETED -> com.awd.teledrive.core.diagnostics.OpOutcome.OK
                Status.CANCELLED -> com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL
                else -> com.awd.teledrive.core.diagnostics.OpOutcome.FAIL
            }
            val opType = if (isDownload) {
                com.awd.teledrive.core.diagnostics.OpType.DOWNLOAD
            } else {
                com.awd.teledrive.core.diagnostics.OpType.UPLOAD
            }
            val waitingCount = synchronized(queueLock) {
                if (isDownload) downloadQueue.size else 0
            }
            val (heapUsed, heapMax) = com.awd.teledrive.core.diagnostics.OperationTracker.heapMbPair()
            val nowMs = System.currentTimeMillis()
            val startWallMs = transferStartTimes.remove(originalId)
                ?: transferStartTimes.remove(targetUniqueId)
                ?: nowMs
            val durMs = (nowMs - startWallMs).coerceAtLeast(0L)
            com.awd.teledrive.core.CrashLog.recordOperation(
                com.awd.teledrive.core.diagnostics.OperationSummary(
                    opId = com.awd.teledrive.core.diagnostics.OperationTracker.nextOpId(opType),
                    type = opType,
                    slotLabel = com.awd.teledrive.core.CrashLog.anonymizeSlot(accountDatabaseManager.activeSlotId.value),
                    startWallMs = startWallMs,
                    endWallMs = nowMs,
                    durationMs = durMs,
                    outcome = outcome,
                    sourceKind = if (isDownload) com.awd.teledrive.core.diagnostics.LocationKind.FOLDER else com.awd.teledrive.core.diagnostics.LocationKind.PHONE,
                    destKind = if (isDownload) com.awd.teledrive.core.diagnostics.LocationKind.PHONE else com.awd.teledrive.core.diagnostics.LocationKind.FOLDER,
                    itemCount = 1,
                    successCount = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.OK) 1 else 0,
                    failCount = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.FAIL) 1 else 0,
                    queueWaitingAtStart = waitingCount,
                    netAtStart = com.awd.teledrive.core.CrashLog.currentNetTransport(),
                    meteredAtStart = com.awd.teledrive.core.CrashLog.currentNetMetered(),
                    tdConnAtStart = com.awd.teledrive.core.CrashLog.currentTdConnection(),
                    tdAuthAtStart = com.awd.teledrive.core.CrashLog.currentTdAuth(),
                    heapUsedMb = heapUsed,
                    heapMaxMb = heapMax
                )
            )
        }

        // Only clear localPath in drive_items if it was a temporary encrypted or staging file
        if (status == Status.COMPLETED && !isDownload && uniqueId.isNotEmpty()) {
            if (localPath.contains("/enc_") || localPath.contains("/exact_")) {
                scope.launch {
                    targetDriveDao.updateLocalPathByUniqueId(uniqueId, null)
                }
            }
        }
    }

    fun trackPreviewDownload(fileId: Int, remoteUniqueId: String, fileName: String, totalSize: Long) {
        val key = remoteUniqueId.ifEmpty { "prev_$fileId" }
        previewSlots[key] = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        _previewTransfers.value = _previewTransfers.value + (key to TransferInfo(
            fileId = fileId,
            remoteUniqueId = key,
            fileName = fileName,
            progress = 0f,
            isDownload = true,
            status = Status.DOWNLOADING,
            totalSize = totalSize,
            downloadedSize = 0L,
            localPath = null
        ))
    }

    private suspend fun migrateUniqueIdLocked(
        oldId: String,
        newUniqueId: String,
        newFileId: Int,
        localPath: String? = null,
        dao: TransferDao = transferDao
    ) {
        if (oldId == newUniqueId && localPath == null && newFileId == 0) return

        synchronized(queueLock) {
            if (oldId != newUniqueId) {
                idMigrationMap[oldId] = newUniqueId
                sessionMigrationAliases[oldId] = newUniqueId
                transferSlots[oldId]?.let { transferSlots[newUniqueId] = it }
                transferStartTimes[oldId]?.let { transferStartTimes[newUniqueId] = it }
                transferSelectionOrders[oldId]?.let { transferSelectionOrders[newUniqueId] = it }
                uploadProgressListeners[oldId]?.let { uploadProgressListeners[newUniqueId] = it }
                uploadScheduler.rename(oldId, newUniqueId)
                pendingUploads.remove(oldId)?.let { pendingUploads[newUniqueId] = it.copy(remoteUniqueId = newUniqueId) }
                laneWaiters.remove(oldId)?.let { laneWaiters[newUniqueId] = it }
            }
            if (activeDownloadId == oldId) {
                activeDownloadId = newUniqueId
            }
            completionDeferreds[oldId]?.let {
                completionDeferreds[newUniqueId] = it
                completionDeferreds.remove(oldId)
            }
        }

        try {
            if (oldId != newUniqueId) {
                val existing = dao.getTransferByUniqueId(newUniqueId)
                if (existing != null) {
                    dao.deleteTransfer(oldId)
                } else {
                    dao.updateUniqueId(oldId, newUniqueId)
                }
            }
            if (newFileId != 0) {
                dao.updateFileId(newUniqueId, newFileId)
            }
            if (localPath != null) {
                dao.updateLocalPath(newUniqueId, localPath)
            }
            val ownerSlot = transferSlots[newUniqueId] ?: transferSlots[oldId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val oldMem = inMemoryTransfers.remove(oldId)
            if (oldMem != null) {
                if (oldId != newUniqueId) {
                    removeTransferFromMemory(oldId)
                }
                indexTransferInMemory(
                    oldMem.copy(
                        remoteUniqueId = newUniqueId,
                        fileId = if (newFileId != 0) newFileId else oldMem.fileId,
                        localPath = localPath ?: oldMem.localPath
                    ),
                    ownerSlot
                )
            } else {
                dao.getTransferByUniqueId(newUniqueId)?.let { indexTransferInMemory(it, ownerSlot) }
            }
        } catch (e: Exception) {
            Log.e("TransferRepo", "Migration failed in DB: ${e.message}")
        }
    }

    fun saveToPublicDownloads(internalPath: String, fileName: String, originalTimestampMillis: Long = 0L): Boolean {
        val source = File(internalPath)
        if (!source.isFile) {
            Log.e("TransferRepo", "Saving download failed: no file at $internalPath")
            return false
        }
        val timestamp = originalTimestampMillis.takeIf { it > 0 }
            ?: runCatching { com.awd.teledrive.core.utils.FileUtils.extractOriginalTimestampMillis(source) }.getOrDefault(0L)
        return kotlinx.coroutines.runBlocking {
            saveToPublicDownloadsFrom(fileName, timestamp) { output -> source.inputStream().use { it.copyTo(output) } }
        }
    }

    /**
     * Saves a new file named [fileName] in the chosen download folder (or Downloads) with the bytes
     * [write] puts into the stream. Never overwrites. When [write] fails, the half-written entry is
     * removed again and false is returned.
     */
    suspend fun saveToPublicDownloadsFrom(
        fileName: String,
        originalTimestampMillis: Long,
        write: suspend (java.io.OutputStream) -> Unit
    ): Boolean {
        return try {
            val name = File(fileName).name
            require(name.isNotBlank() && name != "." && name != "..")
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            val timestamp = originalTimestampMillis
            var custom = secureSettings.getDownloadUri()
            if (!custom.isNullOrEmpty()) {
                val tree = runCatching { DocumentFile.fromTreeUri(context, android.net.Uri.parse(custom)) }.getOrNull()
                if (tree == null || !tree.canWrite()) {
                    // The chosen folder is gone or its permission was taken away: go back to
                    // Downloads (as before 3.12.1) and tell the user once.
                    Log.w("TransferRepo", "Chosen download folder not writable, using Downloads")
                    secureSettings.saveDownloadUri("")
                    custom = null
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(context, R.string.download_folder_lost, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            val resolver = context.contentResolver
            if (custom.isNullOrEmpty() && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var target = File(dir, name)
                var suffix = 1
                while (!target.createNewFile()) {
                    target = File(dir, "${File(name).nameWithoutExtension} (${suffix++})" + File(name).extension.let { if (it.isEmpty()) "" else ".$it" })
                }
                try {
                    target.outputStream().use { write(it) }
                    com.awd.teledrive.core.utils.FileUtils.restoreOriginalTimestampAndScan(context, target, timestamp)
                } catch (e: Exception) { target.delete(); throw e }
            } else {
                val uri = if (!custom.isNullOrEmpty()) {
                    val dir = DocumentFile.fromTreeUri(context, android.net.Uri.parse(custom))
                    // Avoid double extensions (e.g. video.mp4.mp4) on SAF providers that append MIME extensions automatically.
                    val extFromMime = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                    val safeSafName = TransferUpdateMatcher.dedupeSafExtension(name, extFromMime)
                    requireNotNull(dir?.createFile(mime, safeSafName)?.uri)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                } else {
                    // API 24–28 without a custom directory used the legacy branch above.
                    error("Downloads provider requires Android 10")
                }
                try {
                    requireNotNull(resolver.openOutputStream(uri)).use { output -> write(output) }
                    if (custom.isNullOrEmpty()) {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                            if (timestamp > 0) put(MediaStore.MediaColumns.DATE_MODIFIED, timestamp / 1000)
                        }
                        check(resolver.update(uri, values, null, null) > 0)
                    }
                } catch (e: Exception) {
                    runCatching {
                        if (!custom.isNullOrEmpty()) {
                            android.provider.DocumentsContract.deleteDocument(resolver, uri)
                        } else {
                            resolver.delete(uri, null, null)
                        }
                    }
                    throw e
                }
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("TransferRepo", "Saving download failed", e)
            false
        }
    }

    fun updateRemoteUniqueId(oldId: String, newUniqueId: String, newFileId: Int, localPath: String? = null) {
        val resolvedOldId = synchronized(queueLock) { resolveIdLocked(oldId) }
        val targetId = newUniqueId.ifEmpty { resolvedOldId }
        if (migrateInMemoryUpload(resolvedOldId, targetId, newFileId, localPath)) return
        scope.launch {
            dbMutex.withLock {
                val dbResolved = synchronized(queueLock) { resolveIdLocked(oldId) }
                val dbTarget = newUniqueId.ifEmpty { dbResolved }
                migrateUniqueIdLocked(dbResolved, dbTarget, newFileId, localPath)
            }
        }
    }

    suspend fun updateTransferBindingSync(oldId: String, newUniqueId: String, newFileId: Int, localPath: String? = null) {
        val resolvedOldId = synchronized(queueLock) { resolveIdLocked(oldId) }
        val targetId = newUniqueId.ifEmpty { resolvedOldId }
        if (migrateInMemoryUpload(resolvedOldId, targetId, newFileId, localPath)) return
        dbMutex.withLock {
            val dbResolved = synchronized(queueLock) { resolveIdLocked(oldId) }
            val dbTarget = newUniqueId.ifEmpty { dbResolved }
            migrateUniqueIdLocked(dbResolved, dbTarget, newFileId, localPath)
        }
    }

    /**
     * Binds a lazy-queued download slot to its real TDLib [newFileId] and [newUniqueId] when its
     * turn starts in the sequential download queue, returning the effective transfer key.
     */
    suspend fun bindActiveDownload(oldKey: String, newUniqueId: String, newFileId: Int, totalSize: Long = 0L): String {
        return dbMutex.withLock {
            val resolvedOldId = synchronized(queueLock) { resolveIdLocked(oldKey) }
            val targetId = newUniqueId.ifEmpty { resolvedOldId }
            migrateUniqueIdLocked(resolvedOldId, targetId, newFileId, null)
            if (totalSize > 0L) {
                val existing = inMemoryTransfers[targetId]
                if (existing != null && existing.totalSize <= 0L) {
                    val updated = existing.copy(totalSize = totalSize)
                    transferDao.insertTransfer(updated)
                    val ownerSlot = transferSlots[targetId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                    indexTransferInMemory(updated, ownerSlot)
                }
            }
            targetId
        }
    }

    data class BatchDownloadEntry(
        val key: String,
        val fileName: String,
        val totalSize: Long,
        val block: suspend () -> Unit,
        val onDropped: (() -> Unit)? = null
    )

    /**
     * Inserts an entire multi-file download batch into Room and the sequential download queue in
     * a single atomic lock so the in-app Download banner appears immediately with exact `0 / N`
     * count and total size instead of trickling in across dozens of TDLib RPCs.
     */
    fun enqueueDownloadsBatch(
        entries: List<BatchDownloadEntry>,
        slot: String? = null
    ) {
        if (entries.isEmpty()) return
        val enqueuedAt = System.currentTimeMillis()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ownerSlot = slot?.takeIf { it.isNotBlank() }
                ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            val droppedCallbacks = mutableListOf<() -> Unit>()
            var enqueuedAny = false

            dbMutex.withLock {
                val accepted = mutableListOf<BatchDownloadEntry>()
                val isStartingNewBatch = synchronized(queueLock) {
                    if (cancelAllAt >= enqueuedAt || cancelAllDownloadsAt >= enqueuedAt) {
                        entries.forEach { it.onDropped?.let(droppedCallbacks::add) }
                        return@synchronized null
                    }
                    val startingNew = uploadScheduler.isIdle() && activeDownloadId == null && downloadQueue.isEmpty()
                    val seenInBatch = HashSet<String>(entries.size)
                    for (entry in entries) {
                        val key = entry.key
                        val isDuplicate = !seenInBatch.add(key) ||
                            activeDownloadId == key ||
                            downloadQueue.containsKey(key)
                        if (isDuplicate) {
                            entry.onDropped?.let(droppedCallbacks::add)
                            continue
                        }
                        cancelledKeys.remove(key)
                        cancelSignals.remove(key)
                        transferSlots[key] = ownerSlot
                        accepted.add(entry)
                    }
                    startingNew
                }

                if (isStartingNewBatch == null) {
                    droppedCallbacks.forEach { runCatching { it() } }
                    return@launch
                }
                if (accepted.isEmpty()) {
                    droppedCallbacks.forEach { runCatching { it() } }
                    return@launch
                }
                if (isStartingNewBatch) {
                    clearCompletedRowsOnlyLocked()
                }

                val entities = accepted.map { entry ->
                    TransferEntity(
                        remoteUniqueId = entry.key,
                        fileId = 0,
                        fileName = entry.fileName,
                        progress = 0f,
                        isDownload = true,
                        status = Status.QUEUED,
                        totalSize = entry.totalSize.coerceAtLeast(0L),
                        downloadedSize = 0L,
                        localPath = null
                    )
                }
                transferDao.insertTransfers(entities)
                entities.forEach { indexTransferInMemory(it, ownerSlot) }

                synchronized(queueLock) {
                    for (entry in accepted) {
                        downloadQueue[entry.key] = PendingTransfer(
                            remoteUniqueId = entry.key,
                            isDownload = true,
                            block = entry.block,
                            onDropped = entry.onDropped
                        )
                    }
                }
                enqueuedAny = true
            }

            droppedCallbacks.forEach { runCatching { it() } }
            if (enqueuedAny) {
                processDownloadQueue()
            }
        }
    }

    /** Registers an in-memory upload byte progress callback (0f..0.99f) for [key]. */
    fun registerUploadProgressListener(key: String, listener: (Float) -> Unit) {
        uploadProgressListeners[key] = listener
    }

    fun unregisterUploadProgressListener(key: String) {
        val ids = synchronized(queueLock) { idChainLocked(key) }
        ids.forEach { uploadProgressListeners.remove(it) }
    }

    /**
     * Acquires one upload lane from [UploadLaneScheduler] (respecting max 3 parallel uploads and
     * max 1 big upload >= 256 MB / split) for long multi-step uploads such as [runSplitJob] without
     * creating a duplicate transfer row. Releases the lane in `finally` even on cancellation.
     */
    suspend fun <T> withUploadLane(
        key: String,
        isBig: Boolean,
        cancelSignal: CompletableDeferred<Unit>? = null,
        block: suspend () -> T
    ): T {
        val grant = CompletableDeferred<Boolean>()
        val enrolled = synchronized(queueLock) {
            if (!uploadScheduler.enqueue(key, isBig)) {
                false
            } else {
                laneWaiters[key] = grant
                processUploadQueueLocked()
                true
            }
        }
        if (!enrolled) {
            throw kotlinx.coroutines.CancellationException("Upload lane already held for $key")
        }

        val granted = try {
            if (cancelSignal == null) {
                grant.await()
            } else {
                kotlinx.coroutines.selects.select<Boolean> {
                    grant.onAwait { it }
                    cancelSignal.onAwait { false }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            synchronized(queueLock) {
                laneWaiters.remove(key)
                activeLaneHolders.remove(key)
                if (uploadScheduler.cancel(key) == UploadLaneScheduler.CancelResult.WAS_ACTIVE) {
                    processUploadQueueLocked()
                }
            }
            throw e
        }

        if (!granted) {
            synchronized(queueLock) {
                laneWaiters.remove(key)
                activeLaneHolders.remove(key)
                if (uploadScheduler.cancel(key) == UploadLaneScheduler.CancelResult.WAS_ACTIVE) {
                    processUploadQueueLocked()
                }
            }
            throw kotlinx.coroutines.CancellationException("Upload lane cancelled for $key")
        }

        synchronized(queueLock) {
            activeLaneHolders.add(key)
        }
        return try {
            block()
        } finally {
            withContext(NonCancellable) {
                synchronized(queueLock) {
                    laneWaiters.remove(key)
                    activeLaneHolders.remove(key)
                    uploadScheduler.markFinished(key)
                    processUploadQueueLocked()
                }
            }
        }
    }

    fun enqueueTransfer(
        fileId: Int,
        remoteUniqueId: String,
        fileName: String,
        isDownload: Boolean,
        totalSize: Long,
        localPath: String? = null,
        onDropped: (() -> Unit)? = null,
        isBigUpload: Boolean = UploadLaneScheduler.isBigFile(totalSize),
        bypassUploadLane: Boolean = false,
        slot: String? = null,
        submittedAtMs: Long = 0L,
        selectionOrder: Long = 0L,
        block: suspend () -> Unit
    ) {
        val enqueuedAt = System.currentTimeMillis()
        val effectiveSubmittedAt = if (submittedAtMs > 0L) minOf(submittedAtMs, enqueuedAt) else enqueuedAt
        val key = if (remoteUniqueId.isNotEmpty()) remoteUniqueId else "temp_${System.currentTimeMillis()}_$fileId"
        val ownerSlot = slot?.takeIf { it.isNotBlank() }
            ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }

        // T-UPLOAD-02: Vault-parity lock-free in-memory upload enqueue (ZERO Room SQLite, ZERO dbMutex!).
        if (!isDownload) {
            var droppedNow = false
            var shouldLaunchBypass = false
            synchronized(queueLock) {
                val alreadyCancelled = cancelAllAt >= effectiveSubmittedAt ||
                    cancelAllUploadsAt >= effectiveSubmittedAt ||
                    key in cancelledKeys ||
                    cancelSignals[key]?.isCompleted == true
                if (alreadyCancelled) {
                    droppedNow = true
                } else if (!bypassUploadLane && uploadScheduler.contains(key)) {
                    droppedNow = true
                } else {
                    cancelledKeys.remove(key)
                    if (cancelSignals[key]?.isCompleted == true) {
                        cancelSignals.remove(key)
                    }
                    transferSlots[key] = ownerSlot
                    recordUploadStartTime(key, enqueuedAt)
                    if (selectionOrder > 0L) transferSelectionOrders[key] = selectionOrder

                    val startingNewUploadBatch = !bypassUploadLane && uploadScheduler.isIdle()
                    if (startingNewUploadBatch) {
                        _inMemoryUploads.update { cur ->
                            cur.filterValues { it.status != Status.COMPLETED && it.status != "Selesai" }
                        }
                    }

                    val entity = TransferEntity(
                        remoteUniqueId = key,
                        fileId = fileId,
                        fileName = fileName,
                        progress = 0f,
                        isDownload = false,
                        status = if (bypassUploadLane) Status.UPLOADING else Status.QUEUED,
                        totalSize = totalSize,
                        downloadedSize = 0L,
                        localPath = localPath
                    )
                    upsertInMemoryUpload(entity, ownerSlot)
                    val pending = PendingTransfer(key, false, block, onDropped)
                    if (bypassUploadLane) {
                        shouldLaunchBypass = true
                    } else {
                        uploadScheduler.enqueue(key, isBigUpload)
                        pendingUploads[key] = pending
                        processUploadQueueLocked()
                    }
                }
            }
            if (droppedNow) {
                if (onDropped != null) {
                    scope.launch(Dispatchers.IO) { runCatching { onDropped.invoke() } }
                }
                return
            }
            if (shouldLaunchBypass) {
                launchTransferTask(PendingTransfer(key, false, block, onDropped), releaseUploadLane = false)
            }
            return
        }

        // Downloads remain unchanged on Room + dbMutex.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dbMutex.withLock {
                val isStartingNewBatch = synchronized(queueLock) {
                    if (cancelAllAt >= effectiveSubmittedAt ||
                        cancelAllDownloadsAt >= effectiveSubmittedAt ||
                        key in cancelledKeys ||
                        cancelSignals[key]?.isCompleted == true
                    ) {
                        runCatching { onDropped?.invoke() }
                        return@launch
                    }
                    val isDuplicate = activeDownloadId == key || downloadQueue.containsKey(key)
                    if (isDuplicate) {
                        runCatching { onDropped?.invoke() }
                        return@launch
                    }
                    cancelledKeys.remove(key)
                    if (cancelSignals[key]?.isCompleted == true) {
                        cancelSignals.remove(key)
                    }
                    transferSlots[key] = ownerSlot
                    transferStartTimes[key] = enqueuedAt
                    if (selectionOrder > 0L) transferSelectionOrders[key] = selectionOrder
                    uploadScheduler.isIdle() && activeDownloadId == null && downloadQueue.isEmpty()
                }
                if (isStartingNewBatch) {
                    clearCompletedRowsOnlyLocked()
                }
                val queuedEntity = TransferEntity(
                    remoteUniqueId = key,
                    fileId = fileId,
                    fileName = fileName,
                    progress = 0f,
                    isDownload = true,
                    status = Status.QUEUED,
                    totalSize = totalSize,
                    downloadedSize = 0L,
                    localPath = localPath
                )
                transferDao.insertTransfer(queuedEntity)
                indexTransferInMemory(queuedEntity, ownerSlot)
                synchronized(queueLock) {
                    downloadQueue[key] = PendingTransfer(key, true, block, onDropped)
                }
            }
            processDownloadQueue()
        }
    }

    private fun processUploadQueue() {
        synchronized(queueLock) {
            processUploadQueueLocked()
        }
    }

    /** Caller holds [queueLock]. Starts up to 3 parallel uploads (max 1 big >= 256 MB or split). */
    private fun processUploadQueueLocked() {
        val toStart = uploadScheduler.pickNextToStart()
        for (entry in toStart) {
            val waiter = laneWaiters.remove(entry.key)
            if (waiter != null) {
                activeLaneHolders.add(entry.key)
                waiter.complete(true)
                continue
            }
            val pending = pendingUploads.remove(entry.key)
            if (pending == null) {
                uploadScheduler.markFinished(entry.key)
                continue
            }
            launchTransferTask(pending, releaseUploadLane = true)
        }
    }

    private fun processDownloadQueue() {
        synchronized(queueLock) {
            processDownloadQueueLocked()
        }
    }

    /** Caller holds [queueLock]. Keeps downloads sequential on their own lane, independent of uploads. */
    private fun processDownloadQueueLocked() {
        if (activeDownloadId != null || downloadQueue.isEmpty()) return
        val entries = downloadQueue.values.iterator()
        val next = entries.next()
        entries.remove()
        activeDownloadId = next.remoteUniqueId
        launchTransferTask(next, releaseUploadLane = false)
    }

    private fun launchTransferTask(next: PendingTransfer, releaseUploadLane: Boolean) {
        scope.launch {
            var failed = false
            var started = false
            try {
                if (!next.isDownload) {
                    val targetId = synchronized(queueLock) { resolveIdLocked(next.remoteUniqueId) }
                    val entity = _inMemoryUploads.value[targetId]
                    if (entity != null && !isTerminalStatus(entity.status)) {
                        val ownerSlot = transferSlots[targetId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                        upsertInMemoryUpload(entity.copy(status = Status.UPLOADING), ownerSlot)
                    }
                } else {
                    dbMutex.withLock {
                        val targetId = synchronized(queueLock) { resolveIdLocked(next.remoteUniqueId) }
                        val entity = transferDao.getTransferByUniqueId(targetId)
                        if (entity != null && !isTerminalStatus(entity.status)) {
                            transferDao.updateProgress(targetId, entity.progress, Status.DOWNLOADING, entity.downloadedSize)
                            val ownerSlot = transferSlots[targetId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                            indexTransferInMemory(entity.copy(status = Status.DOWNLOADING), ownerSlot)
                        }
                    }
                }

                started = true
                next.block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // D-02: Never mark a cancelled coroutine as FAILED; propagate cancellation cleanly.
                throw e
            } catch (e: Exception) {
                failed = true
                Log.e("TransferRepo", "Error in queued task ${next.remoteUniqueId}: ${e.message}")
            } finally {
                withContext(NonCancellable) {
                    if (!started) runCatching { next.onDropped?.invoke() }
                    // A transfer whose work broke off is never left "running" (the notification
                    // and the list would wait for it forever).
                    if (failed) runCatching {
                        val targetId = synchronized(queueLock) { resolveIdLocked(next.remoteUniqueId) }
                        if (!next.isDownload) {
                            val entity = _inMemoryUploads.value[targetId]
                            if (entity != null && !isTerminalStatus(entity.status)) {
                                val ownerSlot = transferSlots[targetId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                                upsertInMemoryUpload(entity.copy(status = Status.FAILED), ownerSlot)
                            }
                        } else {
                            dbMutex.withLock {
                                val entity = transferDao.getTransferByUniqueId(targetId)
                                if (entity != null && !isTerminalStatus(entity.status)) {
                                    transferDao.updateProgress(targetId, entity.progress, Status.FAILED, entity.downloadedSize)
                                    removeTransferFromMemory(targetId)
                                }
                            }
                        }
                    }
                    // The next file starts as soon as this one's work is over, whatever its status said.
                    synchronized(queueLock) {
                        val chain = idChainLocked(next.remoteUniqueId)
                        if (next.isDownload) {
                            if (activeDownloadId in chain) {
                                activeDownloadId = null
                            }
                            processDownloadQueueLocked()
                        } else if (releaseUploadLane) {
                            chain.forEach { uploadScheduler.markFinished(it) }
                            processUploadQueueLocked()
                        }
                    }
                }
            }
        }
    }

    /** The current id of a transfer whose id may have changed (several times) since it was queued. */
    private fun resolveIdLocked(id: String): String = idChainLocked(id).last()

    /** [id] and every id it was renamed to, in order (cycle-safe, at most 32 steps). */
    private fun idChainLocked(id: String): List<String> {
        val chain = ArrayList<String>(4)
        chain += id
        var current = id
        repeat(32) {
            val next = idMigrationMap[current] ?: return chain
            if (next == current || next in chain) return chain
            chain += next
            current = next
        }
        return chain
    }

    private fun isTerminalStatus(status: String): Boolean =
        status == Status.COMPLETED || status == Status.FAILED || status == Status.CANCELLED ||
            status.startsWith("Failed") || status.startsWith("Gagal")

    fun addTransfer(
        fileId: Int,
        remoteUniqueId: String,
        fileName: String,
        isDownload: Boolean,
        totalSize: Long = 0,
        isCompleted: Boolean = false,
        status: String? = null,
        localPath: String? = null
    ) {
        val key = if (remoteUniqueId.isNotEmpty()) remoteUniqueId else "temp_${System.currentTimeMillis()}_$fileId"
        if (!isDownload) {
            val wasIdle = synchronized(queueLock) { uploadScheduler.isIdle() }
            if (wasIdle && !isCompleted) {
                _inMemoryUploads.update { cur ->
                    cur.filterValues { it.status != Status.COMPLETED && it.status != "Selesai" }
                }
            }
            val nowMs = System.currentTimeMillis()
            recordUploadStartTime(key, nowMs)
            val entity = TransferEntity(
                remoteUniqueId = key,
                fileId = fileId,
                fileName = fileName,
                progress = if (isCompleted) 1f else 0f,
                isDownload = false,
                status = status ?: if (isCompleted) Status.COMPLETED else Status.UPLOADING,
                totalSize = totalSize,
                downloadedSize = if (isCompleted) totalSize else 0L,
                localPath = localPath
            )
            val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            upsertInMemoryUpload(entity, slot)
            return
        }
        scope.launch {
            val wasIdle = synchronized(queueLock) {
                uploadScheduler.isIdle() && activeDownloadId == null && downloadQueue.isEmpty()
            }
            dbMutex.withLock {
                if (wasIdle && !isCompleted) {
                    clearCompletedRowsOnlyLocked()
                }
                val entity = TransferEntity(
                    remoteUniqueId = key,
                    fileId = fileId,
                    fileName = fileName,
                    progress = if (isCompleted) 1f else 0f,
                    isDownload = true,
                    status = status ?: if (isCompleted) Status.COMPLETED else Status.DOWNLOADING,
                    totalSize = totalSize,
                    downloadedSize = if (isCompleted) totalSize else 0L,
                    localPath = localPath
                )
                transferDao.insertTransfer(entity)
                if (!isCompleted) {
                    val slot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                    indexTransferInMemory(entity, slot)
                }
            }
        }
    }

    fun updateTransferManual(remoteUniqueId: String, progress: Float, status: String, throttled: Boolean = false) {
        val targetId = synchronized(queueLock) { resolveIdLocked(remoteUniqueId) }
        val isTerminal = status == Status.COMPLETED ||
            status == Status.FAILED ||
            status == Status.CANCELLED ||
            status.startsWith("Gagal") ||
            status.startsWith("Failed")

        if (throttled && !isTerminal) {
            val now = System.currentTimeMillis()
            val lastTime = lastUpdateMap[targetId] ?: 0L
            val lastProgress = lastProgressMap[targetId] ?: -1f

            if (now - lastTime < 220L && kotlin.math.abs(progress - lastProgress) < 0.02f) {
                return
            }
            lastUpdateMap[targetId] = now
            lastProgressMap[targetId] = progress
        }

        // T-UPLOAD-02: Synchronous in-memory upload update (ZERO dbMutex, ZERO SQLite, accurate dur_ms before releaseUpload!).
        val memEntity = _inMemoryUploads.value[targetId] ?: _inMemoryUploads.value[remoteUniqueId]
        if (memEntity != null) {
            // Never overwrite a permanent user CANCELLED transfer with a late FAILED / progress update.
            if (memEntity.status == Status.CANCELLED && status != Status.CANCELLED) {
                return
            }
            val actualId = memEntity.remoteUniqueId
            val wasAlreadyTerminal = isTerminalStatus(memEntity.status)
            val totalSize = memEntity.totalSize
            val clampedProgress = when {
                status == Status.COMPLETED -> 1.0f
                isTerminal -> progress.coerceIn(0f, 1f)
                else -> maxOf(memEntity.progress, progress.coerceIn(0f, 0.99f)).coerceIn(0f, 0.99f)
            }
            val calculatedSize = when {
                status == Status.COMPLETED -> totalSize
                isTerminal -> (clampedProgress * totalSize).toLong()
                else -> maxOf(memEntity.downloadedSize, (clampedProgress * totalSize).toLong()).coerceIn(0L, totalSize)
            }
            val updated = memEntity.copy(
                progress = clampedProgress,
                status = status,
                downloadedSize = calculatedSize
            )
            val slot = transferSlots[actualId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            upsertInMemoryUpload(updated, slot)
            if (isTerminal) {
                if (targetId != actualId) removeTransferFromMemory(targetId)
                if (remoteUniqueId != actualId) removeTransferFromMemory(remoteUniqueId)
                synchronized(queueLock) {
                    completionDeferreds[actualId]?.complete(Unit)
                    completionDeferreds[targetId]?.complete(Unit)
                    completionDeferreds[remoteUniqueId]?.complete(Unit)
                    val ended = setOf(actualId, targetId, remoteUniqueId)
                    if (ended.any { uploadScheduler.markFinished(it) }) {
                        processUploadQueueLocked()
                    }
                    ended.forEach { uploadProgressListeners.remove(it) }
                }
                if (!wasAlreadyTerminal) {
                    val startMs = consumeUploadStartTime(actualId, targetId, remoteUniqueId)
                    recordUploadOperationDiag(
                        diagKey = actualId,
                        status = status,
                        startWallMs = startMs,
                        bytesDone = if (status == Status.COMPLETED) totalSize else calculatedSize,
                        totalBytes = totalSize,
                        cancelStage = if (status == Status.CANCELLED) "transfer_active" else null,
                        errorReason = if (status.startsWith(Status.FAILED)) status.removePrefix(Status.FAILED).removePrefix(":").trim() else null
                    )
                }
            } else {
                _liveProgressOverlay.update { it + (actualId to LiveProgressTick(clampedProgress, calculatedSize, status)) }
            }
            return
        }

        // Downloads remain on Room + dbMutex.
        scope.launch {
            dbMutex.withLock {
                try {
                    val resolvedId = synchronized(queueLock) { resolveIdLocked(remoteUniqueId) }
                    val entity = inMemoryTransfers[resolvedId]
                        ?: inMemoryTransfers[remoteUniqueId]
                        ?: transferDao.getTransferByUniqueId(resolvedId)
                        ?: transferDao.getTransferByUniqueId(remoteUniqueId)
                    if (entity != null && entity.status == Status.CANCELLED && status != Status.CANCELLED) {
                        return@withLock
                    }
                    val actualId = entity?.remoteUniqueId ?: resolvedId
                    val totalSize = entity?.totalSize ?: 0L
                    val clampedProgress = when {
                        status == Status.COMPLETED -> 1.0f
                        isTerminal -> progress.coerceIn(0f, 1f)
                        else -> maxOf(entity?.progress ?: 0f, progress.coerceIn(0f, 0.99f)).coerceIn(0f, 0.99f)
                    }
                    val calculatedSize = when {
                        status == Status.COMPLETED -> totalSize
                        isTerminal -> (clampedProgress * totalSize).toLong()
                        else -> maxOf(entity?.downloadedSize ?: 0L, (clampedProgress * totalSize).toLong()).coerceIn(0L, totalSize)
                    }

                    if (entity != null) {
                        transferDao.updateProgressFull(actualId, clampedProgress, status, calculatedSize)
                    } else {
                        transferDao.updateProgressOnly(actualId, clampedProgress, status)
                    }
                    if (isTerminal) {
                        removeTransferFromMemory(actualId)
                        if (resolvedId != actualId) removeTransferFromMemory(resolvedId)
                        if (remoteUniqueId != actualId) removeTransferFromMemory(remoteUniqueId)
                    } else if (entity != null) {
                        val slot = transferSlots[actualId] ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                        indexTransferInMemory(entity.copy(progress = clampedProgress, status = status, downloadedSize = calculatedSize), slot)
                        _liveProgressOverlay.update {
                            it + (actualId to LiveProgressTick(clampedProgress, calculatedSize, status))
                        }
                    }

                    if (isTerminal) {
                        synchronized(queueLock) {
                            completionDeferreds[actualId]?.complete(Unit)
                            completionDeferreds[resolvedId]?.complete(Unit)
                            completionDeferreds[remoteUniqueId]?.complete(Unit)
                            val ended = setOf(actualId, resolvedId, remoteUniqueId)
                            if (activeDownloadId in ended) {
                                activeDownloadId = null
                                processDownloadQueueLocked()
                            }
                            if (ended.any { uploadScheduler.markFinished(it) }) {
                                processUploadQueueLocked()
                            }
                            ended.forEach { uploadProgressListeners.remove(it) }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("TransferRepo", "Failed to update progress for $targetId: ${e.message}")
                }
            }
        }
    }

    fun removeTransfer(remoteUniqueId: String) {
        val resolvedId = synchronized(queueLock) { resolveIdLocked(remoteUniqueId) }
        if (_inMemoryUploads.value.containsKey(remoteUniqueId) || _inMemoryUploads.value.containsKey(resolvedId)) {
            _inMemoryUploads.update { cur -> cur - remoteUniqueId - resolvedId }
            removeTransferFromMemory(remoteUniqueId)
            if (resolvedId != remoteUniqueId) removeTransferFromMemory(resolvedId)
            return
        }
        scope.launch {
            dbMutex.withLock {
                transferDao.deleteTransfer(remoteUniqueId)
                removeTransferFromMemory(remoteUniqueId)
            }
        }
    }

    /** A message that is being sent for an upload right now (deleting it is what really stops TDLib). */
    data class ActiveSend(val chatId: Long, val messageId: Long, val fileId: Int, val slot: String = "")
    data class ActiveDownload(val slot: String, val fileId: Int)

    /** Per upload/special-download key: completed when the user cancels it (or cancels all). */
    private val cancelSignals = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val activeSends = java.util.concurrent.ConcurrentHashMap<String, ActiveSend>()
    private val activeDownloads = java.util.concurrent.ConcurrentHashMap<String, ActiveDownload>()

    /** The cancel signal of transfer [key] (created on first use; already completed if cancelled). */
    fun cancelSignal(key: String): CompletableDeferred<Unit> =
        cancelSignals.getOrPut(key) { CompletableDeferred() }.also { if (key in cancelledKeys) it.complete(Unit) }

    /** Creates a brand-new uncompleted cancel signal for a fresh user-initiated transfer attempt. */
    fun freshCancelSignal(key: String): CompletableDeferred<Unit> {
        cancelledKeys.remove(key)
        val fresh = CompletableDeferred<Unit>()
        cancelSignals[key] = fresh
        return fresh
    }

    /** Records a Home upload outcome (`type=upload`) into Diagnostics Black Box once per unique key. */
    fun recordUploadOperationDiag(
        diagKey: String,
        status: String,
        startWallMs: Long = System.currentTimeMillis(),
        itemCount: Int = 1,
        bytesDone: Long = 0L,
        totalBytes: Long = 0L,
        cancelStage: String? = null,
        errorReason: String? = null
    ) {
        if (!recordedUploadDiagKeys.add(diagKey)) return
        if (recordedUploadDiagKeys.size > 4096) {
            recordedUploadDiagKeys.clear()
            recordedUploadDiagKeys.add(diagKey)
        }
        runCatching {
            val outcome = when {
                status == Status.COMPLETED -> com.awd.teledrive.core.diagnostics.OpOutcome.OK
                status == Status.CANCELLED -> com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL
                else -> com.awd.teledrive.core.diagnostics.OpOutcome.FAIL
            }
            val nowMs = System.currentTimeMillis()
            val durMs = (nowMs - startWallMs).coerceAtLeast(0L)
            val (heapUsed, heapMax) = com.awd.teledrive.core.diagnostics.OperationTracker.heapMbPair()
            val waitingCount = synchronized(queueLock) { uploadScheduler.queuedCount() }
            val safeFailStage = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.FAIL) {
                errorReason?.take(48).orEmpty()
            } else ""
            com.awd.teledrive.core.CrashLog.recordOperation(
                com.awd.teledrive.core.diagnostics.OperationSummary(
                    opId = com.awd.teledrive.core.diagnostics.OperationTracker.nextOpId(com.awd.teledrive.core.diagnostics.OpType.UPLOAD),
                    type = com.awd.teledrive.core.diagnostics.OpType.UPLOAD,
                    slotLabel = com.awd.teledrive.core.CrashLog.anonymizeSlot(accountDatabaseManager.activeSlotId.value),
                    startWallMs = startWallMs,
                    endWallMs = nowMs,
                    durationMs = durMs,
                    outcome = outcome,
                    sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.PHONE,
                    destKind = com.awd.teledrive.core.diagnostics.LocationKind.FOLDER,
                    itemCount = itemCount.coerceAtLeast(1),
                    successCount = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.OK) itemCount.coerceAtLeast(1) else 0,
                    failCount = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.FAIL) itemCount.coerceAtLeast(1) else 0,
                    totalBytes = totalBytes.coerceAtLeast(0L),
                    confirmedBytes = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.OK) maxOf(bytesDone, totalBytes) else bytesDone.coerceAtLeast(0L),
                    queueWaitingAtStart = waitingCount,
                    failStage = safeFailStage,
                    cancelStage = cancelStage.orEmpty(),
                    netAtStart = com.awd.teledrive.core.CrashLog.currentNetTransport(),
                    meteredAtStart = com.awd.teledrive.core.CrashLog.currentNetMetered(),
                    tdConnAtStart = com.awd.teledrive.core.CrashLog.currentTdConnection(),
                    tdAuthAtStart = com.awd.teledrive.core.CrashLog.currentTdAuth(),
                    heapUsedMb = heapUsed,
                    heapMaxMb = heapMax
                )
            )
        }
    }

    fun releaseUpload(key: String) {
        cancelSignals.remove(key)
        activeSends.remove(key)
        activeDownloads.remove(key)
        firstByteLoggedKeys.remove(key)
        // Intentionally preserve uploadStartTimes[key] until recordUploadOperationDiag() consumes it (T-UPLOAD-02).
    }

    fun registerActiveSend(key: String, send: ActiveSend) {
        activeSends[key] = send
        // Cancelled while SendMessage was on its way: stop it now.
        if (cancelSignals[key]?.isCompleted == true) stopSend(send)
    }

    fun clearActiveSend(key: String) {
        activeSends.remove(key)
    }

    fun registerActiveDownload(key: String, slot: String, fileId: Int) {
        val dl = ActiveDownload(slot, fileId)
        activeDownloads[key] = dl
        if (cancelSignals[key]?.isCompleted == true) stopDownload(dl)
    }

    fun clearActiveDownload(key: String) {
        activeDownloads.remove(key)
    }

    private fun stopSend(send: ActiveSend) {
        runCatching {
            val targetSlot = send.slot.ifBlank { telegramClient.activeSlotId.value }
            telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.DeleteMessages(send.chatId, longArrayOf(send.messageId), true))
            if (send.fileId != 0) telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelPreliminaryUploadFile(send.fileId))
        }
    }

    private fun stopDownload(dl: ActiveDownload) {
        runCatching {
            if (dl.fileId != 0) {
                val targetSlot = dl.slot.ifBlank { telegramClient.activeSlotId.value }
                telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelDownloadFile(dl.fileId, true))
            }
        }
    }

    /** Signals every transfer whose key is [id] or was renamed to it, and stops its running send/download. */
    private fun signalCancel(id: String) {
        val keys = synchronized(queueLock) {
            (cancelSignals.keys + activeDownloads.keys).filter { it == id || resolveIdLocked(it) == id } + listOf(id)
        }.distinct()
        keys.forEach { key ->
            cancelledKeys.add(key)
            cancelSignals.getOrPut(key) { CompletableDeferred() }.complete(Unit)
            activeSends.remove(key)?.let { stopSend(it) }
            activeDownloads.remove(key)?.let { stopDownload(it) }
        }
    }

    private fun signalCancelAll() {
        cancelSignals.forEach { (key, signal) ->
            cancelledKeys.add(key)
            signal.complete(Unit)
        }
        activeSends.values.forEach { stopSend(it) }
        activeSends.clear()
        activeDownloads.values.forEach { stopDownload(it) }
        activeDownloads.clear()
    }

    private val cancelledKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var cancelAllAt = 0L
    @Volatile private var cancelAllUploadsAt = 0L
    @Volatile private var cancelAllDownloadsAt = 0L

    /**
     * True when the user cancelled this upload (one transfer, or all of them) after [sinceMs]: a split
     * upload then stops for good, while a failed part only pauses it so it can be resumed.
     */
    fun wasCancelledByUser(key: String, sinceMs: Long): Boolean {
        if (cancelAllAt >= sinceMs || cancelAllUploadsAt >= sinceMs) return true
        if (key in cancelledKeys) return true
        return synchronized(queueLock) { idChainLocked(key).any { it in cancelledKeys } }
    }

    /** True when the user cancelled this download (one transfer, or all downloads) after [sinceMs]. */
    fun wasDownloadCancelledByUser(key: String, sinceMs: Long): Boolean {
        if (cancelAllAt >= sinceMs || cancelAllDownloadsAt >= sinceMs) return true
        if (key in cancelledKeys) return true
        return synchronized(queueLock) { idChainLocked(key).any { it in cancelledKeys } }
    }

    fun cancelTransfer(uniqueId: String) {
        val reqMs = System.currentTimeMillis()
        val relatedKeys = synchronized(queueLock) {
            val reverse = idMigrationMap.entries.filter { it.value == uniqueId }.map { it.key }
            (idChainLocked(uniqueId) + reverse).distinct()
        }
        relatedKeys.forEach { key ->
            cancelledKeys.add(key)
            _cancelTransferEvents.tryEmit(key)
        }
        signalCancel(uniqueId)
        if (uniqueId.startsWith("sync_")) {
            _cancelAllEvents.tryEmit(Unit)
        }

        // T-UPLOAD-02: Vault-class instant in-memory cancel for uploads (ZERO dbMutex, ZERO UI-thread disk I/O!).
        val isUploadTransfer = relatedKeys.any { k ->
            _inMemoryUploads.value.containsKey(k) ||
                pendingUploads.containsKey(k) ||
                laneWaiters.containsKey(k) ||
                k in activeLaneHolders ||
                uploadScheduler.contains(k)
        }
        if (isUploadTransfer) {
            UploadLifecycleLogger.cancelReq(uniqueId, 1)
            var removedPending: PendingTransfer? = null
            var removedWaiter: CompletableDeferred<Boolean>? = null
            synchronized(queueLock) {
                relatedKeys.forEach { k ->
                    completionDeferreds[k]?.complete(Unit)
                    if (removedPending == null) {
                        if (k in activeLaneHolders || uploadScheduler.isActive(k)) {
                            // Keep active lane held until launchTransferTask / withUploadLane's finally releases it.
                        } else {
                            val cancelResult = uploadScheduler.cancel(k)
                            if (cancelResult == UploadLaneScheduler.CancelResult.REMOVED_FROM_QUEUE) {
                                removedPending = pendingUploads.remove(k)
                                removedWaiter = laneWaiters.remove(k)
                            }
                        }
                    }
                    uploadProgressListeners.remove(k)
                }
            }
            removedWaiter?.complete(false)
            val entity = relatedKeys.firstNotNullOfOrNull { k -> _inMemoryUploads.value[k] }
            val startWallMs = consumeUploadStartTime(*relatedKeys.toTypedArray(), fallbackMs = reqMs)
            val targetSlot = relatedKeys.firstNotNullOfOrNull { transferSlots[it] }
                ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            if (entity != null) {
                _inMemoryUploads.update { cur ->
                    val next = LinkedHashMap(cur)
                    relatedKeys.forEach { k ->
                        val existing = next[k]
                        if (existing != null && !isTerminalStatus(existing.status)) {
                            next[k] = existing.copy(status = Status.CANCELLED)
                        }
                    }
                    next
                }
            }
            relatedKeys.forEach { k ->
                removeTransferFromMemory(k)
                transferSlots.remove(k)
            }
            UploadLifecycleLogger.cancelVisible(uniqueId, 1, System.currentTimeMillis() - reqMs)
            scope.launch(Dispatchers.IO) {
                if (entity != null && entity.fileId != 0) {
                    runCatching {
                        telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelPreliminaryUploadFile(entity.fileId))
                    }
                }
                runCatching { removedPending?.onDropped?.invoke() }
                recordUploadOperationDiag(
                    diagKey = entity?.remoteUniqueId ?: uniqueId,
                    status = Status.CANCELLED,
                    startWallMs = startWallMs,
                    bytesDone = entity?.downloadedSize ?: 0L,
                    totalBytes = entity?.totalSize ?: 0L,
                    cancelStage = if (removedPending != null) "queued" else "uploading"
                )
                UploadLifecycleLogger.cleanupDone(uniqueId, 1, System.currentTimeMillis() - reqMs)
            }
            return
        }

        // Downloads remain on Room + dbMutex.
        scope.launch {
            dbMutex.withLock {
                var removedPending: PendingTransfer? = null
                val targetIds = synchronized(queueLock) {
                    val reverse = idMigrationMap.entries.filter { it.value == uniqueId }.map { it.key }
                    val chain = (idChainLocked(uniqueId) + reverse).distinct()
                    chain.forEach { k ->
                        completionDeferreds[k]?.complete(Unit)
                        if (removedPending == null) removedPending = downloadQueue.remove(k)
                    }
                    chain
                }
                if (removedPending != null) {
                    runCatching { removedPending?.onDropped?.invoke() }
                    targetIds.forEach { k ->
                        transferDao.updateProgress(k, 0f, Status.CANCELLED, 0L)
                        removeTransferFromMemory(k)
                    }
                    return@withLock
                }

                val entity = targetIds.firstNotNullOfOrNull { k -> transferDao.getTransferByUniqueId(k) } ?: return@withLock
                val targetSlot = targetIds.firstNotNullOfOrNull { transferSlots[it] }
                    ?: accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                if (entity.fileId != 0) {
                    telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelDownloadFile(entity.fileId, true))
                }
                transferDao.updateProgress(entity.remoteUniqueId, entity.progress, Status.CANCELLED, entity.downloadedSize)
                removeTransferFromMemory(entity.remoteUniqueId)
                targetIds.forEach {
                    transferSlots.remove(it)
                    removeTransferFromMemory(it)
                }
            }

            synchronized(queueLock) {
                val chain = idChainLocked(uniqueId)
                if (activeDownloadId in chain) {
                    activeDownloadId = null
                    processDownloadQueueLocked()
                }
            }
        }
    }

    fun cancelAllTransfers(notifyExternal: Boolean = true) {
        cancelAllAt = System.currentTimeMillis()
        serviceUploadBatchTracker.reset()
        serviceDownloadBatchTracker.reset()
        signalCancelAll()
        if (notifyExternal) {
            _cancelAllEvents.tryEmit(Unit)
        }
        val activeUploadsSnapshot = _inMemoryUploads.value.values.filter { !isTerminalStatus(it.status) }
        val (dropped, waiters) = synchronized(queueLock) {
            val waitingCallbacks = downloadQueue.values.mapNotNull { it.onDropped } +
                pendingUploads.values.mapNotNull { it.onDropped }
            val waitingGrants = laneWaiters.values.toList()
            downloadQueue.clear()
            pendingUploads.clear()
            laneWaiters.clear()
            activeLaneHolders.clear()
            uploadScheduler.clear()
            activeDownloadId = null
            completionDeferreds.values.forEach { it.complete(Unit) }
            completionDeferreds.clear()
            idMigrationMap.clear()
            sessionMigrationAliases.clear()
            uploadProgressListeners.clear()
            waitingCallbacks to waitingGrants
        }
        _inMemoryUploads.value = emptyMap()
        waiters.forEach { it.complete(false) }
        scope.launch(Dispatchers.IO) {
            val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
            activeUploadsSnapshot.forEach { item ->
                if (item.fileId != 0) {
                    val targetSlot = transferSlots[item.remoteUniqueId] ?: activeSlot
                    runCatching {
                        telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelPreliminaryUploadFile(item.fileId))
                    }
                }
            }
            dropped.forEach { cb -> launch { runCatching { cb() } } }
            dbMutex.withLock {
                try {
                    val activeItems = transfers.value.values.filter { it.isDownload && !isTerminalStatus(it.status) }
                    activeItems.forEach { item ->
                        if (item.fileId != 0) {
                            val targetSlot = transferSlots[item.remoteUniqueId] ?: activeSlot
                            telegramClient.sendToSlot(targetSlot, org.drinkless.tdlib.TdApi.CancelDownloadFile(item.fileId, true))
                        }
                    }
                    transferSlots.clear()
                    clearTransfersFromMemory()
                    transferDao.clearAll()
                } catch (e: Exception) {
                    Log.e("TransferRepo", "Error cancelling all transfers: ${e.message}")
                }
            }
        }
    }

    /**
     * Vault-class instant single-transition Cancel All for uploads (T-UPLOAD-02):
     * - Cancels ALL queued, preparing, encrypting, flood-wait, active, and split uploads in ONE atomic
     *   in-memory state transition (< 1 ms, ZERO dbMutex, ZERO SQLite, ZERO UI-thread disk I/O).
     * - Never touches running downloads or Move/Copy jobs.
     * - Dispatches TDLib stop commands, onDropped journal/file cleanup, and diagnostics in parallel off UI thread.
     */
    fun cancelAllUploads() {
        val reqMs = System.currentTimeMillis()
        cancelAllUploadsAt = reqMs
        serviceUploadBatchTracker.reset()
        _cancelAllUploadsEvents.tryEmit(Unit)

        val activeUploadsSnapshot = _inMemoryUploads.value.values.filter { !isTerminalStatus(it.status) }
        UploadLifecycleLogger.cancelReq("all", activeUploadsSnapshot.size)

        val (dropped, waiters, sendsToStop) = synchronized(queueLock) {
            val waitingCallbacks = pendingUploads.values.mapNotNull { it.onDropped }
            val waitingGrants = laneWaiters.values.toList()
            val uploadKeys = LinkedHashSet<String>().apply {
                addAll(activeUploadsSnapshot.map { it.remoteUniqueId })
                addAll(pendingUploads.keys)
                addAll(laneWaiters.keys)
                addAll(activeLaneHolders)
                addAll(activeSends.keys)
                addAll(uploadScheduler.activeKeys())
                addAll(uploadScheduler.clear())
            }
            val expandedKeys = LinkedHashSet<String>(uploadKeys)
            uploadKeys.forEach { k ->
                expandedKeys.addAll(idChainLocked(k))
                idMigrationMap.entries.filter { it.value == k }.forEach { expandedKeys.add(it.key) }
            }
            expandedKeys.forEach { k ->
                cancelledKeys.add(k)
                cancelSignals.getOrPut(k) { CompletableDeferred() }.complete(Unit)
                completionDeferreds[k]?.complete(Unit)
                uploadProgressListeners.remove(k)
            }
            pendingUploads.clear()
            laneWaiters.clear()
            activeLaneHolders.clear()
            val sends = activeSends.values.toList()
            activeSends.clear()
            if (activeDownloadId == null && downloadQueue.isEmpty()) {
                sessionMigrationAliases.clear()
            }
            Triple(waitingCallbacks, waitingGrants, sends)
        }

        // Capture real upload start times synchronously BEFORE async cleanup runs.
        val capturedStartTimes = HashMap<String, Long>(activeUploadsSnapshot.size)
        val capturedSlots = HashMap<String, String>(activeUploadsSnapshot.size)
        val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
        for (item in activeUploadsSnapshot) {
            capturedStartTimes[item.remoteUniqueId] = consumeUploadStartTime(item.remoteUniqueId, fallbackMs = reqMs)
            capturedSlots[item.remoteUniqueId] = transferSlots.remove(item.remoteUniqueId) ?: activeSlot
        }

        // ONE single atomic state transition so UI banner & TransfersScreen clear on the very next frame!
        if (activeUploadsSnapshot.isNotEmpty()) {
            _inMemoryUploads.update { cur ->
                val next = LinkedHashMap<String, TransferEntity>(cur.size)
                for ((k, v) in cur) {
                    next[k] = if (!isTerminalStatus(v.status)) v.copy(status = Status.CANCELLED) else v
                }
                next
            }
            val activeKeySet = activeUploadsSnapshot.mapTo(HashSet(activeUploadsSnapshot.size)) { it.remoteUniqueId }
            activeKeySet.forEach { k ->
                inMemoryTransfers.remove(k)
                lastDbPersistMap.remove(k)
            }
            keyBySlotLocalPath.entries.removeIf { it.value in activeKeySet }
            keyBySlotUniqueId.entries.removeIf { it.value in activeKeySet }
            keyBySlotFileId.entries.removeIf { it.value in activeKeySet }
            if (_liveProgressOverlay.value.isNotEmpty()) {
                _liveProgressOverlay.update { cur -> cur.filterKeys { it !in activeKeySet } }
            }
        }

        waiters.forEach { it.complete(false) }
        UploadLifecycleLogger.cancelVisible("all", activeUploadsSnapshot.size, System.currentTimeMillis() - reqMs)

        // All TDLib network stops, disk journal/file drops, and diagnostics run in parallel off UI thread.
        scope.launch(Dispatchers.IO) {
            sendsToStop.forEach { stopSend(it) }
            activeUploadsSnapshot.forEach { item ->
                if (item.fileId != 0) {
                    val targetSlot = capturedSlots[item.remoteUniqueId] ?: activeSlot
                    runCatching {
                        telegramClient.sendToSlot(
                            targetSlot,
                            org.drinkless.tdlib.TdApi.CancelPreliminaryUploadFile(item.fileId)
                        )
                    }
                }
                recordUploadOperationDiag(
                    diagKey = item.remoteUniqueId,
                    status = Status.CANCELLED,
                    startWallMs = capturedStartTimes[item.remoteUniqueId] ?: reqMs,
                    bytesDone = item.downloadedSize,
                    totalBytes = item.totalSize,
                    cancelStage = "cancel_all"
                )
            }
            val cleanupJobs = dropped.map { cb ->
                launch(Dispatchers.IO) { runCatching { cb() } }
            }
            cleanupJobs.forEach { it.join() }
            UploadLifecycleLogger.cleanupDone("all", activeUploadsSnapshot.size, System.currentTimeMillis() - reqMs)
        }
    }

    /**
     * Cancels all active and queued downloads without touching any running uploads or Move/Copy jobs.
     */
    fun cancelAllDownloads() {
        cancelAllDownloadsAt = System.currentTimeMillis()
        val activeDownloadKeysSnapshot = transfers.value.values
            .filter {
                it.isDownload && (
                    it.status == Status.DOWNLOADING ||
                        it.status == Status.QUEUED
                    )
            }
            .map { it.remoteUniqueId }

        val (dropped, downloadsToStop) = synchronized(queueLock) {
            val waitingCallbacks = downloadQueue.values.mapNotNull { it.onDropped }
            val downloadKeys = LinkedHashSet<String>().apply {
                addAll(activeDownloadKeysSnapshot)
                addAll(downloadQueue.keys)
                addAll(activeDownloads.keys)
                activeDownloadId?.let { add(it) }
            }
            val expandedKeys = LinkedHashSet<String>(downloadKeys)
            downloadKeys.forEach { k ->
                expandedKeys.addAll(idChainLocked(k))
                idMigrationMap.entries.filter { it.value == k }.forEach { expandedKeys.add(it.key) }
            }
            expandedKeys.forEach { k ->
                cancelledKeys.add(k)
                cancelSignals.getOrPut(k) { CompletableDeferred() }.complete(Unit)
                completionDeferreds[k]?.complete(Unit)
            }
            downloadQueue.clear()
            activeDownloadId = null
            val dls = activeDownloads.values.toList()
            activeDownloads.clear()
            if (uploadScheduler.isIdle()) {
                sessionMigrationAliases.clear()
            }
            waitingCallbacks to dls
        }
        downloadsToStop.forEach { stopDownload(it) }
        dropped.forEach { runCatching { it() } }

        scope.launch {
            dbMutex.withLock {
                try {
                    val activeSlot = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }
                    val activeDownloadsList = transfers.value.values.filter {
                        it.isDownload && (
                            it.status == Status.DOWNLOADING ||
                                it.status == Status.QUEUED
                            )
                    }
                    activeDownloadsList.forEach { item ->
                        if (item.fileId != 0) {
                            val targetSlot = transferSlots[item.remoteUniqueId] ?: activeSlot
                            telegramClient.sendToSlot(
                                targetSlot,
                                org.drinkless.tdlib.TdApi.CancelDownloadFile(item.fileId, true)
                            )
                        }
                        transferDao.updateProgress(item.remoteUniqueId, item.progress, Status.CANCELLED, item.downloadedSize)
                        transferSlots.remove(item.remoteUniqueId)
                        removeTransferFromMemory(item.remoteUniqueId)
                    }
                } catch (e: Exception) {
                    Log.e("TransferRepo", "Error cancelling all downloads: ${e.message}")
                }
            }
        }
    }

    /**
     * Auto-cleanup before starting a new idle batch: removes only `COMPLETED` rows so `FAILED`
     * rows stay visible in the Transfers screen for user inspection (Q4).
     */
    private suspend fun clearCompletedRowsOnlyLocked() {
        val completedIds = transfers.value.values
            .filter { it.status == Status.COMPLETED || it.status == "Selesai" }
            .map { it.remoteUniqueId }
        for (id in completedIds) {
            transferDao.deleteTransfer(id)
        }
    }

    fun clearCompleted() {
        _inMemoryUploads.update { cur ->
            cur.filterValues { !isTerminalStatus(it.status) && it.status != "Selesai" && it.status != "Dibatalkan" }
        }
        scope.launch {
            dbMutex.withLock {
                transferDao.clearCompleted()
            }
        }
    }

    /**
     * Waits until a transfer is over (completed, failed or cancelled). The waiter is registered
     * before the status is read, and the status is read again every 15 s, so a completion that
     * happened in between (or was signalled under another id) can never leave it waiting forever.
     */
    suspend fun waitForCompletion(remoteUniqueId: String) {
        val deferred = synchronized(queueLock) {
            completionDeferreds.getOrPut(resolveIdLocked(remoteUniqueId)) { CompletableDeferred() }
        }
        try {
            while (!deferred.isCompleted) {
                val currentId = synchronized(queueLock) { resolveIdLocked(remoteUniqueId) }
                val memStatus = _inMemoryUploads.value[currentId]?.status
                val status = memStatus
                    ?: dbMutex.withLock { transferDao.getTransferByUniqueId(currentId)?.status }
                    ?: transfers.value[currentId]?.status
                // Gone from the list (cleared or cancelled) or finished: nothing to wait for.
                if (status == null || isTerminalStatus(status)) return
                kotlinx.coroutines.withTimeoutOrNull(15_000L) { deferred.await() }
            }
        } finally {
            synchronized(queueLock) { completionDeferreds.entries.removeAll { it.value === deferred } }
        }
    }
}
