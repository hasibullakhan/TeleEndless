package com.awd.teledrive.vault

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.gallery.GalleryTelegram
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.awd.teledrive.data.repository.paceBatchSummary
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

sealed interface VaultState {
    data object Loading : VaultState
    /** The key file could not be checked (no connection or Telegram not ready). Never offer setup here. */
    data object NeedsNetwork : VaultState
    data object NotSetUp : VaultState
    data object Locked : VaultState
    data object Unlocked : VaultState
}

/** A new vault that is made but not saved yet: shown to the user, saved when they confirm the recovery code. */
class SetupDraft(val blob: KeyBlob, val vaultKey: ByteArray, val recoveryCode: String)

enum class SetupResult { OK, UPLOAD_FAILED, ALREADY_EXISTS }

sealed interface UnlockResult {
    data object Success : UnlockResult
    data class Wrong(val failedInARow: Int, val lockedForMs: Long, val captureIntruder: Boolean) : UnlockResult
    data class LockedOut(val remainingMs: Long) : UnlockResult
    data object Failed : UnlockResult
}

enum class TransferPhase { QUEUED, ENCRYPTING, UPLOADING, DONE, FAILED, CANCELLED }

data class VaultTransfer(
    val id: String,
    val name: String,
    val totalBytes: Long,
    val doneBytes: Long,
    val phase: TransferPhase,
    val error: VaultNotice? = null,
    /** Folder the file goes into, so the folder can show it while it is on its way. */
    val folderId: String = "0",
    val mime: String = ""
) {
    val isActive: Boolean get() = phase == TransferPhase.QUEUED || phase == TransferPhase.ENCRYPTING || phase == TransferPhase.UPLOADING

    /** 0..1 over the whole job: locking on the phone is the first 10 %, sending the other 90 %. */
    val progress: Float
        get() {
            val part = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
            return when (phase) {
                TransferPhase.QUEUED -> 0f
                TransferPhase.ENCRYPTING -> part * 0.1f
                TransferPhase.UPLOADING -> 0.1f + part * 0.9f
                TransferPhase.DONE -> 1f
                else -> 0f
            }
        }
}

enum class VaultNotice {
    OFFLINE_LIST, UPLOAD_FAILED, TOO_BIG, NO_SPACE, ACTION_FAILED, OPEN_FAILED, EXPORT_DONE, EXPORT_FAILED,
    KEY_NOT_SAVED, KEY_SAVED, KEY_FILE_INVALID, ALREADY_EXISTS, UPLOADS_CANCELLED_ACCOUNT_SWITCH
}

/**
 * The Vault. One instance for the whole app; it follows the open Telegram account.
 *
 * State lives in three places:
 *  - the cloud (Saved Messages): key file, encrypted files, folders. This is the truth.
 *  - this phone: a copy of the key file, an encrypted file list and encrypted previews.
 *  - memory: the keys of an unlocked vault, wiped at every lock.
 */
@Singleton
class VaultManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val session: VaultSession,
    private val store: VaultLocalStore,
    private val cloud: VaultCloud,
    val intruders: IntruderStore,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val transferRepository: com.awd.teledrive.data.repository.TransferRepository,
    private val connectivityObserver: com.awd.teledrive.core.ConnectivityObserver,
    private val telegramClient: com.awd.teledrive.data.remote.TelegramClient
) {
    companion object {
        private const val TAG = "VaultManager"
        /**
         * Biggest file the Vault takes. Telegram allows 2 GB per message for normal accounts, so a
         * bigger encrypted file is sent in parts of [PART_BYTES] and shown as one file.
         */
        const val MAX_FILE_BYTES = 8_000_000_000L
        /** Same part size as the Drive and Gallery use (works for normal and Premium accounts). */
        private const val PART_BYTES = com.awd.teledrive.core.utils.FileUtils.MAX_FILE_SIZE
        private const val UPLOAD_WORKERS = 3
        private const val UPLOAD_DIR = "vault_up"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<VaultState>(VaultState.Loading)
    val state: StateFlow<VaultState> = _state.asStateFlow()

    private val _entries = MutableStateFlow<List<VaultEntry>>(emptyList())
    /** Every entry including the ones in the trash. Use [VaultTree] to pick what to show. */
    val entries: StateFlow<List<VaultEntry>> = _entries.asStateFlow()

    private val _transfers = MutableStateFlow<List<VaultTransfer>>(emptyList())
    val transfers: StateFlow<List<VaultTransfer>> = _transfers.asStateFlow()

    private val uploadBatchTracker =
        com.awd.teledrive.data.repository.TransferBatchSessionTracker(isDownload = false)
    private val _uploadBatchSummary =
        MutableStateFlow<com.awd.teledrive.data.repository.TransferBatchSummary?>(null)
    val uploadBatchSummary: StateFlow<com.awd.teledrive.data.repository.TransferBatchSummary?> =
        _uploadBatchSummary.asStateFlow()

    private val _preparingUploads = MutableStateFlow<Pair<Int, Int>?>(null)
    val preparingUploads: StateFlow<Pair<Int, Int>?> = _preparingUploads.asStateFlow()

    @Volatile private var prepareUploadJob: Job? = null

    fun cancelPreparingUploads() {
        synchronized(uploadBatchLock) {
            while (pendingUploadBatches.isNotEmpty()) {
                pendingUploadBatches.removeFirst().keys.wipe()
            }
        }
        prepareUploadJob?.cancel()
        prepareUploadJob = null
        _preparingUploads.value = null
    }

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _events = MutableSharedFlow<VaultNotice>(extraBufferCapacity = 16)
    val events: SharedFlow<VaultNotice> = _events.asSharedFlow()

    private val statusMutex = Mutex()
    private val syncMutex = Mutex()
    private val chatIds = ConcurrentHashMap<String, Long>()
    private val recentAdds = ConcurrentHashMap<String, Pair<Long, VaultEntry>>()
    private val noThumb = ConcurrentHashMap.newKeySet<String>()
    private val thumbGate = Semaphore(2)
    private val bulkEditGate = Semaphore(4)
    private val pendingFolderCreates = ConcurrentHashMap<String, CompletableDeferred<Long>>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private var lastCloudKeyCheck = 0L

    private val processStartedAt = System.currentTimeMillis()
    private val vaultMoveLaunchLock = Any()
    private val activeVaultMoveJobs = ConcurrentHashMap<String, Job>()
    private val activeVaultMoveSlots = ConcurrentHashMap<String, String>()
    private val cancelledVaultMoveJobIds = ConcurrentHashMap.newKeySet<String>()
    private val vaultMoveJobMutexes = ConcurrentHashMap<String, Mutex>()
    private val vaultMoveFloodUntilMs = ConcurrentHashMap<String, AtomicLong>()
    private val supersededMoveEntries = ConcurrentHashMap<String, MutableSet<String>>()
    private val networkAvailableFlow = MutableStateFlow(true)
    private val moveJobStores = ConcurrentHashMap<String, VaultMoveJobStore>()

    private data class PendingUploadBatch(val uris: List<Uri>, val folderId: String, val slot: String, val keys: VaultKeys)
    private val uploadBatchLock = Any()
    private val pendingUploadBatches = ArrayDeque<PendingUploadBatch>()

    private fun moveJobStore(slot: String): VaultMoveJobStore {
        val clean = slot.ifBlank { "default" }
        return moveJobStores.computeIfAbsent(clean) { s ->
            VaultMoveJobStore(File(store.dir(s), "move_jobs"))
        }
    }

    val activeVaultMoveOps: StateFlow<List<com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress>>
        get() = _activeVaultMoveOps.asStateFlow()
    private val _activeVaultMoveOps = MutableStateFlow<List<com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress>>(emptyList())

    private class UploadJob(
        val transferId: String,
        val uri: Uri,
        val folderId: String,
        val slot: String,
        val createdSec: Long = 0L
    ) {
        /**
         * Own copy of the keys, taken when the file was queued: files waiting in the queue still go
         * up when the vault locks meanwhile (leaving the Vault, auto-lock). Wiped once it was sent.
         */
        @Volatile var keys: VaultKeys? = null
    }

    private val uploadQueue = Channel<UploadJob>(Channel.UNLIMITED)
    /** Jobs by transfer id, kept so a failed or cancelled upload can be tried again. */
    private val jobs = ConcurrentHashMap<String, UploadJob>()

    init {
        // Leftovers of a killed app: decrypted temp files and half-made uploads.
        session.deleteTempFiles()
        try { File(context.cacheDir, UPLOAD_DIR).deleteRecursively() } catch (_: Exception) {}

        // A few files go up at the same time (like the Drive uploads); Telegram shares the bandwidth.
        repeat(UPLOAD_WORKERS) {
            scope.launch {
                for (job in uploadQueue) {
                    try {
                        processUpload(job)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "upload crashed: ${e.message}")
                        setTransfer(job.transferId) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.UPLOAD_FAILED) }
                    }
                }
            }
        }
        scope.launch {
            // The vault may be locked from outside (background timeout): reflect it.
            session.unlocked.collect { open ->
                if (!open) {
                    cancelPreparingUploads()
                    if (_state.value is VaultState.Unlocked) {
                        _entries.value = emptyList()
                        _state.value = VaultState.Locked
                    }
                }
            }
        }
        scope.launch {
            var first = true
            accountDatabaseManager.activeSlotId.collect {
                if (first) {
                    first = false
                } else {
                    // Another Telegram account: its vault is a different one.
                    val hadActiveUploads = _transfers.value.any { it.isActive }
                    cancelPreparingUploads()
                    session.lock()
                    _entries.value = emptyList()
                    // Wipe keys and cancel any queued uploads from the previous account so secret filenames
                    // and live keys never leak across accounts.
                    jobs.values.forEach { oldJob ->
                        cancelled.add(oldJob.transferId)
                        oldJob.keys?.wipe()
                        oldJob.keys = null
                    }
                    jobs.clear()
                    _transfers.value = emptyList()
                    uploadBatchTracker.reset()
                    _uploadBatchSummary.value = null
                    recentAdds.clear()
                    noThumb.clear()
                    if (hadActiveUploads) emit(VaultNotice.UPLOADS_CANCELLED_ACCOUNT_SWITCH)
                    _state.value = VaultState.Loading
                    refreshStatus()
                    resumeVaultMoveJobs(slot())
                }
            }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(
                transferRepository.backgroundOps,
                accountDatabaseManager.activeSlotId
            ) { ops, rawSlot ->
                val activeSlot = rawSlot.ifBlank { "default" }
                ops.values
                    .filter {
                        it.slot.ifBlank { "default" } == activeSlot &&
                            it.kind == com.awd.teledrive.data.repository.TransferRepository.BackgroundOpKind.VAULT_MOVE
                    }
                    .sortedBy { it.startedAtMs }
            }.collect { list ->
                _activeVaultMoveOps.value = list
            }
        }
        scope.launch {
            transferRepository.cancelBackgroundOpEvents.collect { opId ->
                if (activeVaultMoveJobs.containsKey(opId) ||
                    activeVaultMoveSlots.containsKey(opId) ||
                    moveJobStore(slot()).load(opId) != null
                ) {
                    cancelVaultMove(opId)
                }
            }
        }
        scope.launch {
            transferRepository.cancelAllEvents.collect {
                activeVaultMoveJobs.keys.toList().forEach { cancelVaultMove(it) }
            }
        }
        scope.launch(Dispatchers.Default) {
            _transfers
                .map { list ->
                    val items = list.map { t ->
                        val state = when (t.phase) {
                            TransferPhase.ENCRYPTING,
                            TransferPhase.UPLOADING -> com.awd.teledrive.data.repository.BatchItemState.ACTIVE_RUNNING
                            TransferPhase.QUEUED -> com.awd.teledrive.data.repository.BatchItemState.ACTIVE_WAITING
                            TransferPhase.DONE -> com.awd.teledrive.data.repository.BatchItemState.COMPLETED
                            TransferPhase.FAILED,
                            TransferPhase.CANCELLED -> com.awd.teledrive.data.repository.BatchItemState.TERMINAL_OTHER
                        }
                        val total = t.totalBytes.coerceAtLeast(0L)
                        val prog = t.progress.coerceIn(0f, 1f)
                        com.awd.teledrive.data.repository.BatchTrackableItem(
                            key = t.id,
                            fileName = t.name,
                            totalBytes = total,
                            doneBytes = (prog * total).toLong().coerceIn(0L, total),
                            progress = prog,
                            state = state
                        )
                    }
                    uploadBatchTracker.update(items)
                }
                .distinctUntilChanged()
                .paceBatchSummary(250L)
                .collect { summary ->
                    _uploadBatchSummary.value = summary
                }
        }
        scope.launch {
            connectivityObserver.status.collect { status ->
                val online = status == com.awd.teledrive.core.ConnectivityObserver.Status.Available
                networkAvailableFlow.value = online
                if (online) {
                    resumeVaultMoveJobs(slot())
                }
            }
        }
        scope.launch {
            telegramClient.slotUpdates.collect { slotUpdate ->
                val auth = (slotUpdate.update as? TdApi.UpdateAuthorizationState)?.authorizationState
                if (auth is TdApi.AuthorizationStateReady) {
                    scope.launch { resumeVaultMoveJobs(slotUpdate.slotId) }
                }
            }
        }
        scope.launch {
            delay(1_500L)
            resumeVaultMoveJobs(slot())
        }
    }

    private fun slot(): String = accountDatabaseManager.activeSlotId.value.ifBlank { "default" }

    private suspend fun chatId(slot: String): Long? {
        chatIds[slot]?.let { return it }
        val id = cloud.savedChatId(slot) ?: return null
        chatIds[slot] = id
        return id
    }

    private fun emit(notice: VaultNotice) {
        _events.tryEmit(notice)
    }

    // ---- status ------------------------------------------------------------------------------

    fun refreshStatus() {
        scope.launch { statusMutex.withLock { doRefreshStatus() } }
    }

    private suspend fun doRefreshStatus() {
        val slot = slot()
        if (session.currentKeys() != null) {
            _state.value = VaultState.Unlocked
            return
        }
        if (store.readBlob(slot) != null) {
            _state.value = VaultState.Locked
            return
        }
        _state.value = VaultState.Loading
        if (!cloud.isReady(slot)) {
            _state.value = VaultState.NeedsNetwork
            return
        }
        val chat = chatId(slot)
        if (chat == null) {
            _state.value = VaultState.NeedsNetwork
            return
        }
        val result = cloud.findKey(slot, chat)
        val key = result.getOrNull()
        if (result.isFailure) {
            _state.value = VaultState.NeedsNetwork
        } else if (key == null) {
            _state.value = VaultState.NotSetUp
        } else {
            try {
                KeyBlob.parse(key.bytes)
                store.writeBlob(slot, key.bytes)
                _state.value = VaultState.Locked
            } catch (e: Exception) {
                Log.w(TAG, "cloud key unreadable: ${e.message}")
                _state.value = VaultState.NeedsNetwork
            }
        }
    }

    // ---- setup ---------------------------------------------------------------------------------

    suspend fun prepareSetup(password: String): SetupDraft = withContext(Dispatchers.Default) {
        val code = RecoveryCode.generate()
        val (blob, key) = KeyBlob.create(password, code, VaultKdf, VaultKdf.passwordParams(), VaultKdf.recoveryParams())
        SetupDraft(blob, key, code)
    }

    suspend fun finishSetup(draft: SetupDraft): SetupResult = withContext(Dispatchers.IO) {
        val slot = slot()
        val chat = chatId(slot) ?: return@withContext SetupResult.UPLOAD_FAILED
        // Another phone may have made a vault in the meantime: never make a second one.
        val existing = cloud.findKey(slot, chat)
        if (existing.isFailure) return@withContext SetupResult.UPLOAD_FAILED
        if (existing.getOrNull() != null) {
            refreshStatus()
            return@withContext SetupResult.ALREADY_EXISTS
        }
        val bytes = draft.blob.toBytes()
        val ok = uploadKeyFile(slot, chat, bytes, Hex.encode(draft.blob.vaultId), emptyList())
        if (!ok) return@withContext SetupResult.UPLOAD_FAILED
        store.writeBlob(slot, bytes)
        store.resetFailures(slot)
        store.prefs(slot).edit().putBoolean("key_upload_pending", false).apply()
        completeUnlock(draft.vaultKey.copyOf())
        SetupResult.OK
    }

    /** Uses a key file the owner saved earlier (when the key file in Saved Messages is gone). */
    suspend fun importKeyBackup(bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val slot = slot()
        val blob = try { KeyBlob.parse(bytes) } catch (_: Exception) {
            emit(VaultNotice.KEY_FILE_INVALID)
            return@withContext false
        }
        val chat = chatId(slot)
        store.writeBlob(slot, bytes)
        if (chat != null) {
            val ids = cloud.listKeyMessageIds(slot, chat)
            if (!uploadKeyFile(slot, chat, bytes, Hex.encode(blob.vaultId), ids)) {
                store.prefs(slot).edit().putBoolean("key_upload_pending", true).apply()
            }
        }
        _state.value = VaultState.Locked
        true
    }

    private suspend fun uploadKeyFile(slot: String, chat: Long, bytes: ByteArray, vaultIdHex: String, oldIds: List<Long>): Boolean {
        val dir = File(context.cacheDir, UPLOAD_DIR).also { it.mkdirs() }
        val file = File(dir, VaultTag.KEY_FILE_NAME)
        return try {
            file.writeBytes(bytes)
            cloud.putKey(slot, chat, file, vaultIdHex, oldIds).isSuccess
        } catch (e: Exception) {
            false
        } finally {
            file.delete()
        }
    }

    // ---- unlock --------------------------------------------------------------------------------

    suspend fun unlockWithPassword(password: String): UnlockResult = withContext(Dispatchers.Default) {
        val slot = slot()
        val tracker = com.awd.teledrive.core.diagnostics.OperationTracker(
            type = com.awd.teledrive.core.diagnostics.OpType.VAULT_UNLOCK,
            rawSlot = slot,
            sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.VAULT,
            destKind = com.awd.teledrive.core.diagnostics.LocationKind.VAULT
        )
        val wait = store.remainingLockoutMs(slot)
        if (wait > 0) {
            tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "locked_out")
            return@withContext UnlockResult.LockedOut(wait)
        }
        val bytes = store.readBlob(slot) ?: run {
            tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "missing_blob")
            return@withContext UnlockResult.Failed
        }
        val blob = try { KeyBlob.parse(bytes) } catch (_: Exception) {
            tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "blob_parse")
            return@withContext UnlockResult.Failed
        }
        var key = blob.unlockWithPassword(password, VaultKdf)
        if (key == null) {
            // The password may have been changed on another phone: look at the key file in the cloud once.
            val newer = fetchNewerBlob(slot, bytes)
            if (newer != null) {
                key = newer.unlockWithPassword(password, VaultKdf)
                if (key != null) store.writeBlob(slot, newer.toBytes())
            }
        }
        if (key == null) {
            tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.FAIL, errorClass = "wrong_secret")
            return@withContext wrong(slot)
        }
        store.resetFailures(slot)
        if (!completeUnlock(key)) {
            tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL, cancelStage = "screen_closed")
            return@withContext UnlockResult.Failed
        }
        tracker.finish(com.awd.teledrive.core.diagnostics.OpOutcome.OK, items = 1, successCount = 1)
        UnlockResult.Success
    }

    /** Forgot the password: the recovery code opens the vault, then a new password is set. */
    suspend fun unlockWithRecovery(codeInput: String, newPassword: String): UnlockResult = withContext(Dispatchers.Default) {
        val slot = slot()
        val wait = store.remainingLockoutMs(slot)
        if (wait > 0) return@withContext UnlockResult.LockedOut(wait)
        val bytes = store.readBlob(slot) ?: return@withContext UnlockResult.Failed
        val code = RecoveryCode.normalize(codeInput) ?: return@withContext wrong(slot)
        var blob = try { KeyBlob.parse(bytes) } catch (_: Exception) { return@withContext UnlockResult.Failed }
        var key = blob.unlockWithRecovery(code, VaultKdf)
        if (key == null) {
            val newer = fetchNewerBlob(slot, bytes)
            if (newer != null) {
                val k = newer.unlockWithRecovery(code, VaultKdf)
                if (k != null) {
                    key = k
                    blob = newer
                }
            }
        }
        if (key == null) return@withContext wrong(slot)
        store.resetFailures(slot)
        val updated = blob.withNewPassword(key, newPassword, VaultKdf, VaultKdf.passwordParams())
        saveNewBlob(slot, updated)
        if (!completeUnlock(key)) return@withContext UnlockResult.Failed
        UnlockResult.Success
    }

    private fun wrong(slot: String): UnlockResult {
        val n = store.recordFailure(slot)
        return UnlockResult.Wrong(n, VaultPolicy.lockoutMs(n), VaultPolicy.shouldCaptureIntruder(n))
    }

    private suspend fun fetchNewerBlob(slot: String, localBytes: ByteArray): KeyBlob? {
        val now = System.currentTimeMillis()
        if (now - lastCloudKeyCheck < 60_000L) return null
        lastCloudKeyCheck = now
        return try {
            if (!cloud.isReady(slot)) return null
            val chat = chatId(slot) ?: return null
            val found = cloud.findKey(slot, chat).getOrNull() ?: return null
            if (found.bytes.contentEquals(localBytes)) null else KeyBlob.parse(found.bytes)
        } catch (_: Exception) {
            null
        }
    }

    /** Unlock with a vault key that the fingerprint released. */
    fun unlockWithKey(vaultKey: ByteArray) {
        val slot = slot()
        store.resetFailures(slot)
        completeUnlock(vaultKey)
    }

    private fun completeUnlock(vaultKey: ByteArray): Boolean {
        // A fingerprint or password answer that arrives after the owner left the Vault must not
        // open it again in the background (that kept screenshots blocked in the whole app).
        if (!session.isScreenOpen()) {
            vaultKey.fill(0)
            return false
        }
        val slot = slot()
        session.unlock(vaultKey)
        val keys = session.currentKeys()
        if (keys != null) {
            store.readIndex(slot, keys)?.let { cached ->
                val pendingTargets = VaultMoveOverlay.pendingTargetsByEntryId(moveJobStore(slot).loadAll())
                _entries.value = VaultMoveOverlay.applyPendingMoves(cached, pendingTargets)
            }
        }
        _state.value = VaultState.Unlocked
        scope.launch {
            retryPendingKeyUpload(slot)
            resumeVaultMoveJobs(slot)
            refresh()
        }
        return true
    }

    fun lock() {
        val wasUnlocked = _state.value is VaultState.Unlocked
        cancelPreparingUploads()
        session.lock()
        _entries.value = emptyList()
        if (wasUnlocked) {
            _state.value = VaultState.Locked
            com.awd.teledrive.core.CrashLog.record("vault_lock slot=${com.awd.teledrive.core.CrashLog.anonymizeSlot(slot())}")
        }
    }

    // ---- password and recovery code ----------------------------------------------------------------

    suspend fun changePassword(oldPassword: String, newPassword: String): Boolean = withContext(Dispatchers.Default) {
        val keys = session.currentKeys() ?: return@withContext false
        val slot = slot()
        val bytes = store.readBlob(slot) ?: return@withContext false
        val blob = try { KeyBlob.parse(bytes) } catch (_: Exception) { return@withContext false }
        if (blob.unlockWithPassword(oldPassword, VaultKdf) == null) return@withContext false
        saveNewBlob(slot, blob.withNewPassword(keys.vaultKey, newPassword, VaultKdf, VaultKdf.passwordParams()))
        true
    }

    /** Makes a new recovery code (the old one stops working). Returns the code to show once. */
    suspend fun newRecoveryCode(): String? = withContext(Dispatchers.Default) {
        val keys = session.currentKeys() ?: return@withContext null
        val slot = slot()
        val bytes = store.readBlob(slot) ?: return@withContext null
        val blob = try { KeyBlob.parse(bytes) } catch (_: Exception) { return@withContext null }
        val code = RecoveryCode.generate()
        saveNewBlob(slot, blob.withNewRecoveryCode(keys.vaultKey, code, VaultKdf, VaultKdf.recoveryParams()))
        code
    }

    /** Saves the new key file here first, then in the cloud (retried later when the cloud is not reachable). */
    private suspend fun saveNewBlob(slot: String, blob: KeyBlob) {
        val bytes = blob.toBytes()
        store.writeBlob(slot, bytes)
        store.prefs(slot).edit().putBoolean("key_upload_pending", true).apply()
        pushKey(slot, bytes, Hex.encode(blob.vaultId))
    }

    private suspend fun pushKey(slot: String, bytes: ByteArray, vaultIdHex: String) {
        val ok = try {
            val chat = if (cloud.isReady(slot)) chatId(slot) else null
            if (chat == null) false else uploadKeyFile(slot, chat, bytes, vaultIdHex, cloud.listKeyMessageIds(slot, chat))
        } catch (_: Exception) {
            false
        }
        if (ok) {
            store.prefs(slot).edit().putBoolean("key_upload_pending", false).apply()
            emit(VaultNotice.KEY_SAVED)
        } else {
            emit(VaultNotice.KEY_NOT_SAVED)
        }
    }

    private suspend fun retryPendingKeyUpload(slot: String) {
        if (!store.prefs(slot).getBoolean("key_upload_pending", false)) return
        val bytes = store.readBlob(slot) ?: return
        val blob = try { KeyBlob.parse(bytes) } catch (_: Exception) { return }
        pushKey(slot, bytes, Hex.encode(blob.vaultId))
    }

    /** The key file bytes, to let the owner save a backup copy. */
    fun keyBackupBytes(): ByteArray? = store.readBlob(slot())

    /** Saves the key file into a SAF document the owner picked, deleting empty/broken docs on failure (#19). */
    fun writeKeyBackupTo(uri: Uri): Boolean {
        val resolver = context.contentResolver
        val ok = try {
            val bytes = keyBackupBytes()
            if (bytes == null) {
                false
            } else {
                val out = resolver.openOutputStream(uri)
                if (out == null) {
                    false
                } else {
                    out.use {
                        it.write(bytes)
                        it.flush()
                    }
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            runCatching { android.provider.DocumentsContract.deleteDocument(resolver, uri) }
        }
        return ok
    }

    /** Runs key backup export on [VaultManager]'s scope so leaving the screen cannot cut it off (#19). */
    fun exportKeyBackupToUri(uri: Uri) {
        scope.launch {
            val ok = writeKeyBackupTo(uri)
            emit(if (ok) VaultNotice.KEY_SAVED else VaultNotice.KEY_NOT_SAVED)
        }
    }

    /** Reads a key backup file the owner picked (a key file is only a few hundred bytes). */
    fun readKeyBackupFrom(uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(4097)
            var n = 0
            while (n < buf.size) {
                val r = ins.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            if (n > 4096) null else buf.copyOf(n)
        }
    } catch (_: Exception) {
        null
    }

    // ---- fingerprint -----------------------------------------------------------------------------

    fun biometricEnabled(): Boolean = store.prefs(slot()).getString("bio_key", null) != null

    fun saveBiometricKey(iv: ByteArray, wrapped: ByteArray) {
        store.prefs(slot()).edit()
            .putString("bio_iv", Base64Url.encode(iv))
            .putString("bio_key", Base64Url.encode(wrapped))
            .apply()
    }

    fun readBiometricKey(): Pair<ByteArray, ByteArray>? {
        val p = store.prefs(slot())
        val iv = p.getString("bio_iv", null) ?: return null
        val key = p.getString("bio_key", null) ?: return null
        return try { Base64Url.decode(iv) to Base64Url.decode(key) } catch (_: Exception) { null }
    }

    fun clearBiometric() {
        store.prefs(slot()).edit().remove("bio_iv").remove("bio_key").apply()
    }

    fun currentVaultKeyCopy(): ByteArray? = session.currentKeys()?.vaultKey?.copyOf()

    fun biometricAlias(): String = "teledrive_vault_bio_" + slot()

    // ---- intruder alert --------------------------------------------------------------------------

    fun intruderEnabled(): Boolean = store.prefs(slot()).getBoolean("intruder_enabled", false)

    fun setIntruderEnabled(on: Boolean) {
        store.prefs(slot()).edit().putBoolean("intruder_enabled", on).apply()
    }

    fun activeSlotId(): String = slot()

    fun lockedUntil(): Long = store.lockedUntil(slot())

    fun failedAttempts(): Int = store.failedAttempts(slot())

    // ---- the file list -----------------------------------------------------------------------------

    /** Reads Saved Messages again and replaces the list. Keeps the saved list when the cloud cannot be read. */
    suspend fun refresh(): Boolean {
        val liveKeys = session.currentKeys() ?: return false
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        if (!syncMutex.tryLock()) {
            localKeys.wipe()
            return false
        }
        _syncing.value = true
        try {
            val slot = slot()
            if (!cloud.isReady(slot)) {
                emit(VaultNotice.OFFLINE_LIST)
                return false
            }
            val chat = chatId(slot)
            if (chat == null) {
                emit(VaultNotice.OFFLINE_LIST)
                return false
            }
            val scanned = cloud.scan(slot, chat, localKeys)
            if (scanned == null) {
                emit(VaultNotice.OFFLINE_LIST)
                return false
            }
            if (session.currentKeys() !== liveKeys || slot() != slot) return false
            // A file uploaded while the scan ran may be missing from it: keep what was added in the last 2 minutes,
            // except drop any stale optimistic folder with messageId == 0L that is no longer being created.
            val now = System.currentTimeMillis()
            val have = scanned.map { it.id }.toHashSet()
            val extras = recentAdds.values
                .filter { (_, entry) ->
                    entry.id !in have &&
                        (entry.messageId != 0L || pendingFolderCreates.containsKey(entry.id))
                }
                .filter { now - it.first < 120_000L }
                .map { it.second }
            val pendingTargets = VaultMoveOverlay.pendingTargetsByEntryId(moveJobStore(slot).loadAll())
            val merged = VaultMoveOverlay.applyPendingMoves(scanned + extras, pendingTargets)
            recentAdds.entries.removeIf {
                now - it.value.first >= 120_000L ||
                    (it.value.second.messageId == 0L && !pendingFolderCreates.containsKey(it.key))
            }
            _entries.value = merged
            store.writeIndex(slot, localKeys, merged)
            purgeExpiredTrash()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "refresh failed: ${e.message}")
            emit(VaultNotice.OFFLINE_LIST)
            return false
        } finally {
            localKeys.wipe()
            _syncing.value = false
            syncMutex.unlock()
        }
    }

    private fun persistIndex() {
        val keys = session.currentKeys() ?: return
        store.writeIndex(slot(), keys, _entries.value)
    }

    private fun putEntry(entry: VaultEntry) {
        _entries.update { list -> list.filter { it.id != entry.id } + entry }
    }

    private fun captionFor(keys: VaultKeys, entry: VaultEntry): String = when (entry) {
        is VaultEntry.File -> VaultMeta.sealFile(
            keys.metaKey,
            VaultFileMeta(entry.id, entry.name, entry.mime, entry.size, entry.folder, entry.created, entry.trashedAt, entry.partCount)
        )
        is VaultEntry.Folder -> VaultMeta.sealFolder(
            keys.metaKey,
            VaultFolderMeta(entry.id, entry.name, entry.parentId, entry.created, entry.trashedAt)
        )
    }

    /** Waits for an optimistic folder upload if needed so caption edits/deletes have its real Telegram message id. */
    private suspend fun resolveMessageId(entry: VaultEntry): Long {
        if (entry.messageId != 0L) return entry.messageId
        pendingFolderCreates[entry.id]?.await()?.let { id ->
            if (id != 0L) return id
        }
        return _entries.value.firstOrNull { it.id == entry.id }?.messageId ?: 0L
    }

    /** Writes the changed entry to its Telegram message, then to the list. */
    private suspend fun rewrite(old: VaultEntry, changed: VaultEntry): Boolean {
        val keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return false
        try {
            val slot = slot()
            val chat = chatId(slot) ?: return false
            val msgId = resolveMessageId(old)
            if (msgId == 0L) return false
            if (session.currentKeys() == null || slot() != slot) return false
            val withId = when (changed) {
                is VaultEntry.File -> changed.copy(messageId = msgId)
                is VaultEntry.Folder -> changed.copy(messageId = msgId)
            }
            val caption = captionFor(keys, withId)
            if (caption.length > VaultTag.MAX_CAPTION) return false
            if (!cloud.editCaption(slot, chat, msgId, caption)) return false
            if (session.currentKeys() != null && slot() == slot) {
                putEntry(withId)
            }
            return true
        } finally {
            keys.wipe()
        }
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    // ---- folders and files ----------------------------------------------------------------------------

    suspend fun createFolder(name: String, parentId: String): Boolean = withContext(Dispatchers.IO) {
        val keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return@withContext false
        val slot = slot()
        val chat = chatId(slot) ?: run {
            keys.wipe()
            emit(VaultNotice.ACTION_FAILED)
            return@withContext false
        }
        val id = VaultMeta.newId()
        val folder = VaultEntry.Folder(0L, id, VaultMeta.cleanName(name), parentId, nowSec(), 0L)
        val pendingMsgId = CompletableDeferred<Long>()
        pendingFolderCreates[id] = pendingMsgId

        // Show the new folder immediately in Vault UI before the Telegram upload finishes.
        putEntry(folder)
        recentAdds[id] = System.currentTimeMillis() to folder
        persistIndex()

        scope.launch {
            val dir = File(context.cacheDir, UPLOAD_DIR).also { it.mkdirs() }
            val tmp = File(dir, "tnv-$id.bin")
            try {
                FileOutputStream(tmp).use { out -> VaultCrypto.encryptStream(keys.fileKey, java.io.ByteArrayInputStream(ByteArray(0)), out) }
                val latest = (_entries.value.firstOrNull { it.id == id } as? VaultEntry.Folder) ?: folder
                val msg = cloud.upload(slot, chat, tmp, captionFor(keys, latest), {}, { null })
                val current = (_entries.value.firstOrNull { it.id == id } as? VaultEntry.Folder) ?: latest
                val saved = current.copy(messageId = msg.id)
                if (slot() == slot) {
                    putEntry(saved)
                    recentAdds[id] = System.currentTimeMillis() to saved
                    persistIndex()
                }
                pendingMsgId.complete(msg.id)
            } catch (e: CancellationException) {
                pendingMsgId.complete(0L)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "createFolder failed: ${e.message}")
                // Reconcile against cloud before removing: an upload timeout can happen after Telegram accepted the message.
                val landed = runCatching {
                    cloud.scan(slot, chat, keys)?.firstOrNull { it is VaultEntry.Folder && it.id == id } as? VaultEntry.Folder
                }.getOrNull()
                if (landed != null && landed.messageId != 0L) {
                    if (slot() == slot) {
                        putEntry(landed)
                        recentAdds[id] = System.currentTimeMillis() to landed
                        persistIndex()
                    }
                    pendingMsgId.complete(landed.messageId)
                } else {
                    if (slot() == slot) {
                        _entries.update { list -> list.filter { it.id != id } }
                        recentAdds.remove(id)
                        persistIndex()
                    }
                    pendingMsgId.complete(0L)
                    emit(VaultNotice.ACTION_FAILED)
                }
            } finally {
                pendingFolderCreates.remove(id, pendingMsgId)
                tmp.delete()
                keys.wipe()
            }
        }
        true
    }

    suspend fun rename(entry: VaultEntry, newName: String): Boolean = withContext(Dispatchers.IO) {
        val slot = slot()
        supersedePendingMoveItems(slot, setOf(entry.id))
        val clean = VaultMeta.cleanName(newName)
        val changed = when (entry) {
            is VaultEntry.File -> entry.copy(name = clean)
            is VaultEntry.Folder -> entry.copy(name = clean)
        }
        val ok = rewrite(entry, changed)
        if (ok) persistIndex() else emit(VaultNotice.ACTION_FAILED)
        ok
    }

    private fun startTransferServiceCompat() {
        runCatching {
            val intent = android.content.Intent(context, com.awd.teledrive.data.service.TransferService::class.java)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun recordVaultMoveFloodWait(slot: String, retryAfterSec: Int) {
        val waitSec = (retryAfterSec + 1).coerceIn(2, com.awd.teledrive.data.repository.MoveCopyQueuePlanner.MAX_FLOOD_WAIT_SEC)
        val until = System.currentTimeMillis() + waitSec * 1000L
        val gate = vaultMoveFloodUntilMs.getOrPut(slot) { AtomicLong(0L) }
        while (true) {
            val prev = gate.get()
            if (prev >= until) break
            if (gate.compareAndSet(prev, until)) break
        }
    }

    /**
     * Marks any still-PENDING move items for [entryIds] in [slot] as SKIPPED before a newer
     * rename, move, trash, restore, or permanent delete runs so an older background move worker
     * can never overwrite the newer encrypted caption in Telegram.
     */
    private suspend fun supersedePendingMoveItems(slot: String, entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        val cleanSlot = slot.ifBlank { "default" }
        val jobStore = moveJobStore(cleanSlot)
        val jobs = runCatching { jobStore.loadAll() }.getOrDefault(emptyList())
        for (job in jobs) {
            val jobMutex = vaultMoveJobMutexes.getOrPut(job.jobId) { Mutex() }
            jobMutex.withLock {
                val latest = runCatching { jobStore.load(job.jobId) }.getOrNull() ?: return@withLock
                val updated = VaultMoveOverlay.supersedeEntries(latest, entryIds)
                if (updated !== latest) {
                    supersededMoveEntries.getOrPut(job.jobId) { ConcurrentHashMap.newKeySet() }.addAll(entryIds)
                    runCatching { jobStore.save(updated) }
                }
            }
        }
    }

    fun cancelVaultMove(opId: String) {
        cancelledVaultMoveJobIds.add(opId)
        transferRepository.removeBackgroundOp(opId)
        var targetSlot: String? = null
        val running = synchronized(vaultMoveLaunchLock) {
            targetSlot = activeVaultMoveSlots.remove(opId)
            activeVaultMoveJobs.remove(opId)
        }
        running?.cancel()
        val resolvedSlot = targetSlot ?: slot()
        scope.launch {
            runCatching { running?.join() }
            runCatching { moveJobStore(resolvedSlot).delete(opId) }
            supersededMoveEntries.remove(opId)
            vaultMoveJobMutexes.remove(opId)
        }
    }

    /**
     * Stops and awaits all running Vault move jobs belonging to [slot], clears their progress
     * indicators, and deletes their journals. Called before wiping slot storage on logout.
     */
    suspend fun stopAndCancelVaultMovesForSlot(slot: String) {
        val clean = slot.ifBlank { "default" }
        val toStop = synchronized(vaultMoveLaunchLock) {
            val matchingIds = activeVaultMoveSlots.entries
                .filter { it.value == clean }
                .map { it.key }
            matchingIds.mapNotNull { id ->
                cancelledVaultMoveJobIds.add(id)
                activeVaultMoveSlots.remove(id)
                supersededMoveEntries.remove(id)
                transferRepository.removeBackgroundOp(id)
                activeVaultMoveJobs.remove(id)?.also { it.cancel() }
            }
        }
        toStop.forEach { runCatching { it.join() } }
        runCatching { moveJobStore(clean).deleteAll() }
    }

    fun resumeVaultMoveJobs(targetSlot: String = slot()) {
        val cleanSlot = targetSlot.ifBlank { "default" }
        scope.launch {
            val jobStore = moveJobStore(cleanSlot)
            runCatching {
                jobStore.orphanDirs()
                    .filter { it.lastModified() < processStartedAt }
                    .forEach { it.deleteRecursively() }
            }
            val pending = runCatching { jobStore.loadAll() }.getOrDefault(emptyList())
            if (pending.isEmpty()) return@launch
            if (!cloud.isReady(cleanSlot)) return@launch
            for (job in pending) {
                if (job.jobId in cancelledVaultMoveJobIds || job.isComplete) {
                    runCatching { jobStore.delete(job.jobId) }
                    continue
                }
                launchVaultMoveJob(cleanSlot, job)
            }
        }
    }

    private fun launchVaultMoveJob(slot: String, job: VaultMoveJob) {
        val cleanSlot = slot.ifBlank { "default" }
        val jobId = job.jobId
        var myJob: Job? = null
        val jobToStart: Job = synchronized(vaultMoveLaunchLock) {
            val existing = activeVaultMoveJobs[jobId]
            if (existing != null && existing.isActive) return
            cancelledVaultMoveJobIds.remove(jobId)
            val created = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    runVaultMoveJob(cleanSlot, jobId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Vault move job $jobId stopped unexpectedly: ${e.message}")
                } finally {
                    val removed = synchronized(vaultMoveLaunchLock) {
                        val self = myJob
                        val wasRemoved = self != null && activeVaultMoveJobs.remove(jobId, self)
                        if (wasRemoved) activeVaultMoveSlots.remove(jobId)
                        wasRemoved
                    }
                    if (removed) {
                        transferRepository.removeBackgroundOp(jobId)
                    }
                }
            }
            myJob = created
            activeVaultMoveJobs[jobId] = created
            activeVaultMoveSlots[jobId] = cleanSlot
            created
        }
        jobToStart.start()
    }

    private suspend fun runVaultMoveJob(slot: String, jobId: String) {
        val jobStore = moveJobStore(slot)
        var currentJob = jobStore.load(jobId) ?: return
        val jobMutex = vaultMoveJobMutexes.getOrPut(jobId) { Mutex() }

        fun isCancelled(): Boolean = jobId in cancelledVaultMoveJobIds

        var journalDirty = false
        var debouncedSaveJob: Job? = null
        var lastPublishedOp: com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress? = null

        fun publishProgress(job: VaultMoveJob, waitingNet: Boolean = false, floodSec: Int = 0) {
            if (isCancelled()) return
            // Privacy rule: Vault notifications and banners NEVER carry file or folder names.
            val next = com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress(
                opId = job.jobId,
                slot = slot,
                kind = com.awd.teledrive.data.repository.TransferRepository.BackgroundOpKind.VAULT_MOVE,
                destLabel = "",
                completed = job.completedCount,
                total = job.totalCount,
                waitingForNetwork = waitingNet,
                waitingFloodSec = floodSec,
                startedAtMs = job.createdAt
            )
            if (next == lastPublishedOp) return
            lastPublishedOp = next
            transferRepository.updateBackgroundOp(next)
        }

        suspend fun flushJournalNow() {
            jobMutex.withLock {
                debouncedSaveJob?.cancel()
                debouncedSaveJob = null
                if (journalDirty && !isCancelled()) {
                    runCatching { jobStore.save(currentJob) }
                    journalDirty = false
                }
            }
        }

        suspend fun updateItemAt(index: Int, transform: (VaultMoveJobItem) -> VaultMoveJobItem): VaultMoveJob {
            return jobMutex.withLock {
                val nextItems = currentJob.items.toMutableList()
                nextItems[index] = transform(nextItems[index])
                val updated = currentJob.copy(items = nextItems)
                currentJob = updated
                journalDirty = true
                if (debouncedSaveJob?.isActive != true) {
                    debouncedSaveJob = scope.launch {
                        delay(450L)
                        flushJournalNow()
                    }
                }
                publishProgress(updated)
                updated
            }
        }

        suspend fun awaitNetworkAndFloodGate() {
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (isCancelled()) throw CancellationException("Vault move cancelled")
                if (!networkAvailableFlow.value || !cloud.isReady(slot)) {
                    publishProgress(currentJob, waitingNet = true, floodSec = 0)
                    delay(2_000L)
                    continue
                }
                val gateUntil = vaultMoveFloodUntilMs[slot]?.get() ?: 0L
                val remainingMs = gateUntil - System.currentTimeMillis()
                if (remainingMs > 0L) {
                    val remSec = ((remainingMs + 999L) / 1000L).toInt().coerceAtLeast(1)
                    publishProgress(currentJob, waitingNet = false, floodSec = remSec)
                    delay(minOf(remainingMs, 1_000L))
                    continue
                }
                return
            }
        }

        publishProgress(currentJob)
        startTransferServiceCompat()

        val pendingIndices = currentJob.items.indices.filter {
            currentJob.items[it].state == VaultMoveItemState.PENDING
        }
        try {
            if (pendingIndices.isNotEmpty()) {
                val cursor = AtomicInteger(0)
                val workerCount = minOf(5, pendingIndices.size)
                coroutineScope {
                    (0 until workerCount).map {
                        async {
                            while (true) {
                                val pos = cursor.getAndIncrement()
                                if (pos >= pendingIndices.size) break
                                val idx = pendingIndices[pos]
                                var attempt = currentJob.items[idx].attempts
                                while (true) {
                                    awaitNetworkAndFloodGate()
                                    val item = currentJob.items[idx]
                                    if (item.state != VaultMoveItemState.PENDING) break
                                    if (item.entryId in supersededMoveEntries[jobId].orEmpty()) {
                                        updateItemAt(idx) { it.copy(state = VaultMoveItemState.SKIPPED) }
                                        break
                                    }
                                    if (com.awd.teledrive.data.repository.MoveCopyQueuePlanner.hasReachedAttemptCap(attempt)) {
                                        updateItemAt(idx) { it.copy(state = VaultMoveItemState.SKIPPED, attempts = attempt) }
                                        break
                                    }

                                    when (val res = cloud.editCaptionDetailed(slot, currentJob.chatId, item.messageId, item.sealedCaption)) {
                                        is VaultCloud.EditCaptionResult.Ok -> {
                                            updateItemAt(idx) { it.copy(state = VaultMoveItemState.DONE) }
                                            break
                                        }
                                        is VaultCloud.EditCaptionResult.FloodWait -> {
                                            recordVaultMoveFloodWait(slot, res.retryAfterSec)
                                            continue
                                        }
                                        is VaultCloud.EditCaptionResult.TerminalError -> {
                                            updateItemAt(idx) { it.copy(state = VaultMoveItemState.SKIPPED) }
                                            break
                                        }
                                        is VaultCloud.EditCaptionResult.TransientError -> {
                                            attempt++
                                            updateItemAt(idx) { it.copy(attempts = attempt) }
                                            if (com.awd.teledrive.data.repository.MoveCopyQueuePlanner.hasReachedAttemptCap(attempt)) {
                                                updateItemAt(idx) { it.copy(state = VaultMoveItemState.SKIPPED, attempts = attempt) }
                                                break
                                            }
                                            delay(com.awd.teledrive.data.repository.MoveCopyQueuePlanner.computeBackoffMs(attempt, null))
                                        }
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) {
                flushJournalNow()
            }
        }

        val finalJob = currentJob
        if (finalJob.isComplete && !isCancelled()) {
            runCatching { jobStore.delete(jobId) }
            supersededMoveEntries.remove(jobId)
            vaultMoveJobMutexes.remove(jobId)
            transferRepository.removeBackgroundOp(jobId)
            transferRepository.emitBackgroundOpCompleted(
                com.awd.teledrive.data.repository.TransferRepository.BackgroundOpCompletion(
                    opId = jobId,
                    kind = com.awd.teledrive.data.repository.TransferRepository.BackgroundOpKind.VAULT_MOVE,
                    completed = finalJob.doneCount,
                    skipped = finalJob.totalCount - finalJob.doneCount
                )
            )
            if (finalJob.doneCount < finalJob.totalCount) {
                emit(VaultNotice.ACTION_FAILED)
            }
        }
    }

    suspend fun move(items: List<VaultEntry>, targetFolderId: String): Boolean = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext true
        val keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return@withContext false
        val slot = slot()
        val chat = chatId(slot) ?: run {
            keys.wipe()
            emit(VaultNotice.ACTION_FAILED)
            return@withContext false
        }

        supersedePendingMoveItems(slot, items.map { it.id }.toSet())

        val updatedById = LinkedHashMap<String, VaultEntry>(items.size)
        val jobItems = ArrayList<VaultMoveJobItem>(items.size)
        var anyFailedToPrepare = false

        try {
            val snapshot = _entries.value
            for (entry in items) {
                if (entry is VaultEntry.Folder && VaultTree.wouldLoop(snapshot, entry, targetFolderId)) continue
                val alreadyInTarget = when (entry) {
                    is VaultEntry.File -> entry.folder == targetFolderId
                    is VaultEntry.Folder -> entry.parentId == targetFolderId
                }
                if (alreadyInTarget) continue

                val msgId = resolveMessageId(entry)
                if (msgId == 0L) {
                    anyFailedToPrepare = true
                    continue
                }
                val changed: VaultEntry = when (entry) {
                    is VaultEntry.File -> entry.copy(folder = targetFolderId, messageId = msgId)
                    is VaultEntry.Folder -> entry.copy(parentId = targetFolderId, messageId = msgId)
                }
                val sealedCaption = captionFor(keys, changed)
                if (sealedCaption.length > VaultTag.MAX_CAPTION) {
                    anyFailedToPrepare = true
                    continue
                }
                updatedById[entry.id] = changed
                jobItems.add(
                    VaultMoveJobItem(
                        entryId = entry.id,
                        messageId = msgId,
                        targetFolderId = targetFolderId,
                        sealedCaption = sealedCaption,
                        isFolder = entry is VaultEntry.Folder,
                        state = VaultMoveItemState.PENDING
                    )
                )
            }
        } finally {
            // Wipe private key copy immediately after pre-sealing encrypted captions!
            keys.wipe()
        }

        if (jobItems.isEmpty()) {
            if (anyFailedToPrepare) emit(VaultNotice.ACTION_FAILED)
            return@withContext !anyFailedToPrepare
        }

        // Apply immediately in memory and encrypted local index so UI updates instantaneously
        _entries.update { list -> list.map { updatedById[it.id] ?: it } }
        persistIndex()

        val jobId = "vm_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
        val job = VaultMoveJob(
            jobId = jobId,
            slot = slot,
            chatId = chat,
            targetFolderId = targetFolderId,
            createdAt = System.currentTimeMillis(),
            items = jobItems
        )
        runCatching { moveJobStore(slot).save(job) }
        launchVaultMoveJob(slot, job)
        if (anyFailedToPrepare) emit(VaultNotice.ACTION_FAILED)
        !anyFailedToPrepare
    }

    /**
     * Runs a resilient caption-edit batch (for Trash or Restore) inside [VaultManager]'s own scope
     * so leaving the Vault screen never aborts in-flight Telegram edits, and FLOOD_WAITs are retried
     * safely with the shared per-slot gate.
     */
    private suspend fun executeResilientCaptionBatch(
        slot: String,
        chat: Long,
        keys: VaultKeys,
        updates: Map<String, Pair<VaultEntry, VaultEntry>>
    ): Boolean {
        val task = scope.async {
            try {
                // Pre-resolve and seal captions while key copy is alive.
                val sealedItems = ArrayList<Triple<VaultEntry, Long, String>>(updates.size)
                val failedOriginals = java.util.Collections.synchronizedList(ArrayList<VaultEntry>())
                for ((old, changed) in updates.values) {
                    val msgId = resolveMessageId(old)
                    if (msgId == 0L) {
                        failedOriginals.add(old)
                        continue
                    }
                    val withId = when (changed) {
                        is VaultEntry.File -> changed.copy(messageId = msgId)
                        is VaultEntry.Folder -> changed.copy(messageId = msgId)
                    }
                    val caption = captionFor(keys, withId)
                    if (caption.length > VaultTag.MAX_CAPTION) {
                        failedOriginals.add(old)
                        continue
                    }
                    sealedItems.add(Triple(old, msgId, caption))
                }

                coroutineScope {
                    sealedItems.map { (old, msgId, caption) ->
                        async {
                            bulkEditGate.withPermit {
                                var attempt = 0
                                while (true) {
                                    val gateUntil = vaultMoveFloodUntilMs[slot]?.get() ?: 0L
                                    val remainingMs = gateUntil - System.currentTimeMillis()
                                    if (remainingMs > 0L) {
                                        delay(minOf(remainingMs, 2_000L))
                                        continue
                                    }
                                    if (com.awd.teledrive.data.repository.MoveCopyQueuePlanner.hasReachedAttemptCap(attempt)) {
                                        failedOriginals.add(old)
                                        break
                                    }
                                    when (val res = cloud.editCaptionDetailed(slot, chat, msgId, caption)) {
                                        is VaultCloud.EditCaptionResult.Ok -> break
                                        is VaultCloud.EditCaptionResult.FloodWait -> {
                                            recordVaultMoveFloodWait(slot, res.retryAfterSec)
                                            continue
                                        }
                                        is VaultCloud.EditCaptionResult.TerminalError -> {
                                            failedOriginals.add(old)
                                            break
                                        }
                                        is VaultCloud.EditCaptionResult.TransientError -> {
                                            attempt++
                                            if (com.awd.teledrive.data.repository.MoveCopyQueuePlanner.hasReachedAttemptCap(attempt)) {
                                                failedOriginals.add(old)
                                                break
                                            }
                                            delay(com.awd.teledrive.data.repository.MoveCopyQueuePlanner.computeBackoffMs(attempt, null))
                                        }
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }

                if (failedOriginals.isNotEmpty() && slot() == slot) {
                    val rollback = failedOriginals.associateBy { it.id }
                    if (session.currentKeys() != null) {
                        _entries.update { list -> list.map { rollback[it.id] ?: it } }
                        persistIndex()
                    } else {
                        // Vault locked while edits were running: keep on-disk encrypted index consistent.
                        store.readIndex(slot, keys)?.let { cached ->
                            val fixed = cached.map { rollback[it.id] ?: it }
                            store.writeIndex(slot, keys, fixed)
                        }
                    }
                    emit(VaultNotice.ACTION_FAILED)
                    return@async false
                }
                true
            } finally {
                keys.wipe()
            }
        }
        return try {
            task.await()
        } catch (ce: CancellationException) {
            // Caller (e.g. VaultViewModel) left screen while task continues safely in VaultManager.scope.
            true
        }
    }

    suspend fun moveToTrash(items: List<VaultEntry>): Boolean = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext true
        val keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return@withContext false
        val slot = slot()
        val chat = chatId(slot) ?: run {
            keys.wipe()
            emit(VaultNotice.ACTION_FAILED)
            return@withContext false
        }
        supersedePendingMoveItems(slot, items.map { it.id }.toSet())
        val now = nowSec()
        val updates = items.associate { entry ->
            val changed: VaultEntry = when (entry) {
                is VaultEntry.File -> entry.copy(trashedAt = now)
                is VaultEntry.Folder -> entry.copy(trashedAt = now)
            }
            entry.id to (entry to changed)
        }
        // Apply immediately in memory so large Vault bulk deletes feel instant, then sync captions reliably.
        _entries.update { list -> list.map { updates[it.id]?.second ?: it } }
        persistIndex()

        executeResilientCaptionBatch(slot, chat, keys, updates)
    }

    suspend fun restore(items: List<VaultEntry>): Boolean = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext true
        val keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return@withContext false
        val slot = slot()
        val chat = chatId(slot) ?: run {
            keys.wipe()
            emit(VaultNotice.ACTION_FAILED)
            return@withContext false
        }
        supersedePendingMoveItems(slot, items.map { it.id }.toSet())
        val all = _entries.value
        val updates = items.associate { entry ->
            val parentOk = entry.parentId == VaultTree.ROOT ||
                all.firstOrNull { it.id == entry.parentId }?.let { !it.isTrashed } == true
            val parent = if (parentOk) entry.parentId else VaultTree.ROOT
            val changed: VaultEntry = when (entry) {
                is VaultEntry.File -> entry.copy(trashedAt = 0, folder = parent)
                is VaultEntry.Folder -> entry.copy(trashedAt = 0, parentId = parent)
            }
            entry.id to (entry to changed)
        }
        _entries.update { list -> list.map { updates[it.id]?.second ?: it } }
        persistIndex()

        val tracker = com.awd.teledrive.core.diagnostics.OperationTracker(
            type = com.awd.teledrive.core.diagnostics.OpType.VAULT_RESTORE,
            rawSlot = slot,
            sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.TRASH,
            destKind = com.awd.teledrive.core.diagnostics.LocationKind.VAULT,
            itemCount = items.size
        )
        val ok = executeResilientCaptionBatch(slot, chat, keys, updates)
        tracker.finish(
            outcome = if (ok) com.awd.teledrive.core.diagnostics.OpOutcome.OK else com.awd.teledrive.core.diagnostics.OpOutcome.FAIL,
            items = items.size,
            successCount = if (ok) items.size else 0,
            failCount = if (ok) 0 else items.size
        )
        ok
    }

    /** Deletes for good: the Telegram messages of the items (and everything inside folders) are removed. */
    suspend fun deleteForever(items: List<VaultEntry>): Boolean = withContext(Dispatchers.IO) {
        val slot = slot()
        val chat = chatId(slot) ?: run { emit(VaultNotice.ACTION_FAILED); return@withContext false }
        supersedePendingMoveItems(slot, items.map { it.id }.toSet())
        items.forEach { pendingFolderCreates[it.id]?.await() }
        val local = _entries.value
        val refreshed = items.any { it is VaultEntry.Folder || (it is VaultEntry.File && it.partCount > 1) }
        val all = if (refreshed) {
            val localKeys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return@withContext false
            try {
                cloud.scan(slot, chat, localKeys) ?: return@withContext false
            } finally {
                localKeys.wipe()
            }
        } else local
        val doomed = LinkedHashMap<String, VaultEntry>()
        for (e in items) {
            val current = all.firstOrNull { it.id == e.id }
            if (current == null || current.trashedAt != e.trashedAt || slot() != slot) {
                emit(VaultNotice.ACTION_FAILED)
                return@withContext false
            }
            doomed[e.id] = current
            if (e is VaultEntry.Folder) VaultTree.descendants(all, e.id).forEach { doomed[it.id] = it }
        }
        supersedePendingMoveItems(slot, doomed.keys)
        val removed = mutableSetOf<String>()
        val files = doomed.values.filterIsInstance<VaultEntry.File>()
        val partIds = files.flatMap { it.partIds }
        val deletedParts = cloud.delete(slot, chat, partIds)
        val ready = files.filter { file -> file.partIds.all { it in deletedParts } &&
            (file.partsComplete || refreshed) }
        val deletedHeads = cloud.delete(slot, chat, ready.map { it.messageId })
        ready.filter { it.messageId in deletedHeads }.forEach { removed += it.id }

        val folders = doomed.values.filterIsInstance<VaultEntry.Folder>()
        while (true) {
            val leaves = VaultTree.deletableFolders(folders, all, removed)
            if (leaves.isEmpty()) break
            val gone = cloud.delete(slot, chat, leaves.map { it.messageId })
            if (gone.isEmpty()) break
            leaves.filter { it.messageId in gone }.forEach { removed += it.id }
        }
        if (slot != slot()) return@withContext false
        removed.forEach { id ->
            store.deleteThumb(slot, id)
            recentAdds.remove(id)
        }
        if (removed.isNotEmpty()) {
            _entries.update { list -> list.filter { it.id !in removed } }
            persistIndex()
        }
        if (removed.size < doomed.size) {
            emit(VaultNotice.ACTION_FAILED)
            return@withContext false
        }
        true
    }

    suspend fun emptyTrash(): Boolean = deleteForever(VaultTree.trashRoots(_entries.value))

    private suspend fun purgeExpiredTrash() {
        val expired = VaultTree.expiredTrash(_entries.value, nowSec(), VaultPolicy.TRASH_DAYS)
        if (expired.isNotEmpty()) deleteForever(expired)
    }

    // ---- upload ---------------------------------------------------------------------------------------------

    /**
     * Adds files to the upload queue. Each is encrypted on the phone, then sent to Saved Messages.
     * If a previous batch is still being prepared, subsequent picks are queued instead of dropped.
     */
    fun enqueueUploads(uris: List<Uri>, folderId: String) {
        if (uris.isEmpty()) return
        val baseKeys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) } ?: return
        val slot = slot()
        val picked = uris.toList()
        picked.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        val batch = PendingUploadBatch(picked, folderId, slot, baseKeys)
        synchronized(uploadBatchLock) {
            pendingUploadBatches.addLast(batch)
            if (prepareUploadJob?.isActive == true) return
            prepareUploadJob = scope.launch {
                drainPendingUploadBatches()
            }
        }
    }

    private suspend fun drainPendingUploadBatches() {
        try {
            while (true) {
                val batch = synchronized(uploadBatchLock) {
                    if (pendingUploadBatches.isEmpty()) {
                        prepareUploadJob = null
                        null
                    } else {
                        pendingUploadBatches.removeFirst()
                    }
                } ?: break

                try {
                    if (slot() != batch.slot || session.currentKeys() == null) {
                        continue
                    }
                    val batchBaseMs = System.currentTimeMillis()
                    val total = batch.uris.size
                    _preparingUploads.value = 0 to total
                    val gate = Semaphore(6)
                    val completed = AtomicInteger(0)
                    val lastUiUpdateMs = AtomicLong(0L)
                    val described = coroutineScope {
                        batch.uris.map { uri ->
                            async {
                                gate.withPermit {
                                    ensureActive()
                                    val meta = com.awd.teledrive.core.utils.FileTimestampResolver.inspectUriFast(context, uri)
                                    val done = completed.incrementAndGet()
                                    val now = android.os.SystemClock.uptimeMillis()
                                    val prev = lastUiUpdateMs.get()
                                    if (done == total || (now - prev >= 40L && lastUiUpdateMs.compareAndSet(prev, now))) {
                                        _preparingUploads.value = done to total
                                    }
                                    uri to meta
                                }
                            }
                        }.awaitAll()
                    }
                    if (slot() != batch.slot || session.currentKeys() == null) {
                        continue
                    }
                    val resolvedMs = com.awd.teledrive.core.utils.FileTimestampResolver.resolveBatchMillis(
                        candidates = described.map { it.second.timestampMillis },
                        batchBaseMs = batchBaseMs
                    )
                    val newTransfers = ArrayList<VaultTransfer>(described.size)
                    val newJobs = ArrayList<UploadJob>(described.size)
                    described.forEachIndexed { idx, (uri, meta) ->
                        val id = VaultMeta.newId()
                        val createdSec = (resolvedMs[idx] / 1000L).coerceAtLeast(1L)
                        newTransfers.add(
                            VaultTransfer(
                                id = id,
                                name = meta.displayName,
                                totalBytes = meta.sizeBytes.coerceAtLeast(0),
                                doneBytes = 0,
                                phase = TransferPhase.QUEUED,
                                folderId = batch.folderId,
                                mime = meta.mimeType
                            )
                        )
                        val job = UploadJob(id, uri, batch.folderId, batch.slot, createdSec = createdSec)
                        job.keys = VaultKeys(batch.keys.vaultKey.copyOf())
                        jobs[id] = job
                        newJobs.add(job)
                    }
                    _transfers.update { it + newTransfers }
                    newJobs.forEach { uploadQueue.trySend(it) }
                } finally {
                    batch.keys.wipe()
                }
            }
        } finally {
            _preparingUploads.value = null
            synchronized(uploadBatchLock) {
                while (pendingUploadBatches.isNotEmpty()) {
                    pendingUploadBatches.removeFirst().keys.wipe()
                }
                prepareUploadJob = null
            }
        }
    }

    fun cancelTransfer(id: String) {
        cancelled.add(id)
        setTransfer(id) { if (it.phase == TransferPhase.QUEUED) it.copy(phase = TransferPhase.CANCELLED) else it }
    }

    /** Cancels any preparing upload batch and all active/queued Vault uploads. */
    fun cancelAllUploads() {
        cancelPreparingUploads()
        val activeIds = _transfers.value.filter { it.isActive }.map { it.id }
        activeIds.forEach { cancelTransfer(it) }
    }

    /** Sends a failed or cancelled file again (the phone must still have it). */
    fun retryTransfer(id: String) {
        val job = jobs[id] ?: return
        val current = _transfers.value.firstOrNull { it.id == id } ?: return
        if (current.phase != TransferPhase.FAILED && current.phase != TransferPhase.CANCELLED) return
        if (session.currentKeys() == null) return
        cancelled.remove(id)
        if (job.keys == null) job.keys = session.currentKeys()?.let { VaultKeys(it.vaultKey.copyOf()) }
        setTransfer(id) { it.copy(phase = TransferPhase.QUEUED, doneBytes = 0, error = null) }
        uploadQueue.trySend(job)
    }

    fun clearFinishedTransfers() {
        _transfers.update { list -> list.filter { it.isActive } }
        val keep = _transfers.value.map { it.id }.toSet()
        jobs.keys.retainAll(keep)
    }

    private fun setTransfer(id: String, change: (VaultTransfer) -> VaultTransfer) {
        _transfers.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private class SourceInfo(val name: String, val size: Long, val mime: String)

    private fun describe(uri: Uri): SourceInfo {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) name = c.getString(n)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        } catch (_: Exception) {
        }
        val cleaned = VaultMeta.cleanName(name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file")
        var mime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        if (mime.isNullOrBlank() || mime == "application/octet-stream") {
            val ext = cleaned.substringAfterLast('.', "").lowercase()
            val guess = if (ext.isNotEmpty()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
            mime = guess ?: mime ?: "application/octet-stream"
        }
        return SourceInfo(cleaned, size, mime)
    }

    private suspend fun processUpload(job: UploadJob) {
        val id = job.transferId
        if (cancelled.remove(id)) {
            job.keys?.wipe()
            job.keys = null
            setTransfer(id) { it.copy(phase = TransferPhase.CANCELLED) }
            return
        }
        val live = job.keys ?: session.currentKeys()
        if (live == null) {
            setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.ACTION_FAILED) }
            return
        }
        // Own copies of the keys: an upload that is already running may finish after the vault locked.
        val fileKey = live.fileKey.copyOf()
        val metaKey = live.metaKey.copyOf()
        val thumbKeys = VaultKeys(live.vaultKey.copyOf())
        val slot = job.slot
        val info = describe(job.uri)
        val dir = File(context.cacheDir, UPLOAD_DIR).also { it.mkdirs() }
        val tmp = File(dir, "tnv-$id.bin")
        try {
            if (info.size > MAX_FILE_BYTES) {
                setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.TOO_BIG) }
                return
            }
            val needed = if (info.size > 0) {
                val encrypted = VaultCrypto.encryptedLength(info.size)
                // A split upload also needs room for one part copy at a time.
                encrypted + (if (encrypted > PART_BYTES) PART_BYTES else 0L) + 64L * 1024 * 1024
            } else 0L
            if (info.size > 0 && dir.usableSpace < needed) {
                setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.NO_SPACE) }
                return
            }
            val chat = chatId(slot)
            if (chat == null) {
                setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.UPLOAD_FAILED) }
                return
            }

            setTransfer(id) { it.copy(phase = TransferPhase.ENCRYPTING, doneBytes = 0) }

            // 1. Preview picture (from the original), kept only encrypted on this phone. Some videos
            // make the system's frame reader hang: after 20 s the file goes up without a preview
            // instead of holding up this upload slot.
            val thumbWork = scope.async {
                runCatching {
                    when {
                        info.mime.startsWith("image/") -> VaultThumbnails.fromImage { try { context.contentResolver.openInputStream(job.uri) } catch (_: Exception) { null } }
                        info.mime.startsWith("video/") -> VaultThumbnails.fromVideo(context, job.uri)
                        else -> null
                    }
                }.getOrNull()
            }
            val thumb: ByteArray? = withTimeoutOrNull(20_000L) { thumbWork.await() }

            // 2. Encrypt into a temporary file.
            var plainSize = 0L
            val input = context.contentResolver.openInputStream(job.uri) ?: throw java.io.IOException("Cannot read file")
            input.use { ins ->
                FileOutputStream(tmp).use { out ->
                    VaultCrypto.encryptStream(fileKey, ins, out) { done ->
                        plainSize = done
                        if (cancelled.contains(id)) throw CancellationException("cancelled")
                        setTransfer(id) { it.copy(doneBytes = done, totalBytes = maxOf(it.totalBytes, done)) }
                    }
                }
            }
            if (plainSize > MAX_FILE_BYTES) {
                setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.TOO_BIG) }
                return
            }

            // 3. Send. The name, size and folder travel inside the encrypted caption. A file over 2 GB
            // goes in parts: parts 2, 3 ... first, part 1 (with the file's caption) last, so the
            // Vault never lists a file whose parts are not all stored.
            val entryId = VaultMeta.newId()
            val created = if (job.createdSec > 0L) job.createdSec else nowSec()
            val encryptedSize = tmp.length()
            val partCount = ((encryptedSize + PART_BYTES - 1) / PART_BYTES).toInt().coerceAtLeast(1)
            val meta = VaultFileMeta(entryId, info.name, info.mime, plainSize, job.folderId, created, 0, partCount)
            val caption = VaultMeta.sealFile(metaKey, meta)
            setTransfer(id) { it.copy(phase = TransferPhase.UPLOADING, doneBytes = 0, totalBytes = encryptedSize) }

            suspend fun send(file: File, text: String, before: Long): TdApi.Message {
                var attempt = 0
                var floodWaits = 0
                while (true) {
                    try {
                        return cloud.upload(
                            slot, chat, file, text,
                            { bytes -> setTransfer(id) { it.copy(doneBytes = before + bytes) } },
                            { if (cancelled.contains(id)) "cancelled" else null }
                        )
                    } catch (e: GalleryTelegram.UploadAborted) {
                        throw CancellationException("cancelled")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val retryAfter = (e as? GalleryTelegram.TelegramError)?.retryAfterSec
                        if (retryAfter != null && retryAfter > 0 && floodWaits < 10) {
                            // Telegram asked to slow down: wait as long as it said (not counted as a failure).
                            floodWaits++
                            delay(((retryAfter + 1) * 1000L).coerceAtMost(15 * 60_000L))
                            continue
                        }
                        attempt++
                        if (attempt >= 3) throw e
                        delay(attempt * 4000L)
                    }
                }
            }

            val partIds = ArrayList<Long>()
            val message: TdApi.Message = if (partCount == 1) {
                send(tmp, caption, 0L)
            } else {
                try {
                    var sentBeforePart = 0L
                    for (index in 1 until partCount) {
                        val start = index * PART_BYTES
                        val sliceLen = minOf(PART_BYTES, encryptedSize - start)
                        val slice = File(dir, "tnv-$id.p$index")
                        try {
                            copyRange(tmp, start, sliceLen, slice)
                            val partCaption = VaultMeta.sealPart(metaKey, VaultPartMeta(entryId, index, partCount))
                            partIds += send(slice, partCaption, sentBeforePart).id
                            sentBeforePart += sliceLen
                        } finally {
                            slice.delete()
                        }
                    }
                    val first = File(dir, "tnv-$id.p0")
                    try {
                        copyRange(tmp, 0L, PART_BYTES, first)
                        // Progress of part 1 continues smoothly after the other parts.
                        send(first, caption, sentBeforePart)
                    } finally {
                        first.delete()
                    }
                } catch (e: Throwable) {
                    // Nothing half-stored stays behind in Saved Messages.
                    if (partIds.isNotEmpty()) {
                        withContext(kotlinx.coroutines.NonCancellable) { runCatching { cloud.delete(slot, chat, partIds) } }
                    }
                    throw e
                }
            }

            // 4. Remember it.
            val entry = VaultEntry.File(message.id, entryId, info.name, info.mime, plainSize, job.folderId, created, 0, partCount, partIds.toList())
            if (thumb != null) store.writeThumb(slot, thumbKeys, entryId, thumb)
            if (session.currentKeys() != null && slot() == slot) {
                putEntry(entry)
                recentAdds[entryId] = System.currentTimeMillis() to entry
                persistIndex()
            }
            setTransfer(id) { it.copy(phase = TransferPhase.DONE, doneBytes = it.totalBytes) }
            jobs.remove(id)
        } catch (e: CancellationException) {
            setTransfer(id) { it.copy(phase = TransferPhase.CANCELLED) }
        } catch (e: Exception) {
            val detail = (e as? GalleryTelegram.TelegramError)
                ?.let { "code=${it.code} msg=${it.message}" }
                ?: "${e.javaClass.simpleName}: ${e.message}"
            Log.w(TAG, "upload failed (id=$id): $detail", e)
            setTransfer(id) { it.copy(phase = TransferPhase.FAILED, error = VaultNotice.UPLOAD_FAILED) }
        } finally {
            job.keys?.wipe()
            job.keys = null
            cancelled.remove(id)
            tmp.delete()
            fileKey.fill(0)
            metaKey.fill(0)
            thumbKeys.wipe()
        }
    }

    /** Copies [length] bytes of [src] from [offset] into a new file [dst] (one part of a split upload). */
    private fun copyRange(src: File, offset: Long, length: Long, dst: File) {
        java.io.FileInputStream(src).channel.use { input ->
            FileOutputStream(dst).channel.use { out ->
                var position = offset
                var left = length
                while (left > 0) {
                    val n = input.transferTo(position, left, out)
                    if (n <= 0) break
                    position += n
                    left -= n
                }
            }
        }
        if (dst.length() != length) throw java.io.IOException("Could not prepare a part of the file")
    }

    // ---- open, export, previews -------------------------------------------------------------------------------

    /** Downloads the encrypted copy, decrypts it into [output] and frees Telegram's cached copy. */
    private suspend fun downloadAndDecrypt(keys: VaultKeys, entry: VaultEntry.File, output: java.io.OutputStream): Boolean {
        val slot = slot()
        val chat = chatId(slot) ?: return false
        if (!entry.partsComplete) return false
        // A split file: every part is downloaded, then the parts are read in order as one stream.
        val pieces = ArrayList<VaultCloud.DownloadedCipher>()
        return try {
            for (messageId in entry.allMessageIds) {
                pieces += cloud.download(slot, chat, messageId, minOf(entry.size, PART_BYTES)) ?: return false
            }
            val streams = pieces.map { it.file.inputStream() }
            java.io.SequenceInputStream(java.util.Collections.enumeration(streams)).buffered().use { ins ->
                VaultCrypto.decryptStream(keys.fileKey, ins, output)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "decrypt failed: ${e.message}")
            false
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { pieces.forEach { cloud.forget(slot, it.fileId) } }
        }
    }

    /** Decrypts to a temporary file and returns it. The file is deleted when the vault locks. */
    suspend fun openFile(entry: VaultEntry.File): File? = withContext(Dispatchers.IO) {
        val liveKeys = session.currentKeys() ?: return@withContext null
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        val dir = File(session.tempDir(), entry.id).also { it.mkdirs() }
        val target = File(dir, VaultMeta.cleanName(entry.name))
        var completed = false
        try {
            if (target.isFile && target.length() == entry.size) {
                completed = true
                return@withContext target
            }
            val ok = try {
                FileOutputStream(target).use { out -> downloadAndDecrypt(localKeys, entry, out) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!ok || session.currentKeys() == null) {
                if (!ok) emit(VaultNotice.OPEN_FAILED)
                return@withContext null
            }
            completed = true
            target
        } finally {
            if (!completed) {
                runCatching { target.delete() }
            }
            localKeys.wipe()
        }
    }

    /** Decrypts a file into [output] (a copy saved to the phone's storage). Flushes and closes [output]. */
    suspend fun exportFile(entry: VaultEntry.File, output: java.io.OutputStream): Boolean = withContext(Dispatchers.IO) {
        val liveKeys = session.currentKeys() ?: return@withContext false
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        try {
            val ok = try {
                output.use { out ->
                    val done = downloadAndDecrypt(localKeys, entry, out)
                    if (done) out.flush()
                    done
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            emit(if (ok) VaultNotice.EXPORT_DONE else VaultNotice.EXPORT_FAILED)
            ok
        } finally {
            localKeys.wipe()
        }
    }

    /**
     * Decrypts and exports [entry] to SAF [uri] inside [VaultManager]'s own scope so screen navigation
     * or auto-lock cannot leave a half-written file behind. Deletes [uri] on any failure or cancellation (#19).
     */
    fun exportFileToUri(entry: VaultEntry.File, uri: Uri) {
        val liveKeys = session.currentKeys()
        if (liveKeys == null) {
            runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            emit(VaultNotice.EXPORT_FAILED)
            return
        }
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        scope.launch {
            val resolver = context.contentResolver
            var ok = false
            try {
                val out = try { resolver.openOutputStream(uri) } catch (_: Exception) { null }
                if (out != null) {
                    ok = try {
                        out.use { stream ->
                            val done = downloadAndDecrypt(localKeys, entry, stream)
                            if (done) stream.flush()
                            done
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                }
            } finally {
                localKeys.wipe()
                if (!ok) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { android.provider.DocumentsContract.deleteDocument(resolver, uri) }
                    }
                }
            }
            emit(if (ok) VaultNotice.EXPORT_DONE else VaultNotice.EXPORT_FAILED)
        }
    }

    /**
     * The preview stored on this phone right away (null when there is none), and whether it is an
     * older small one that [thumbnail] can replace with a sharp one.
     */
    suspend fun storedThumbnail(entry: VaultEntry.File): Pair<ByteArray, Boolean>? = withContext(Dispatchers.IO) {
        val liveKeys = session.currentKeys() ?: return@withContext null
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        try {
            store.readThumbWithKind(slot(), localKeys, entry.id)
        } finally {
            localKeys.wipe()
        }
    }

    /**
     * The preview picture of a file, from this phone or (for small pictures and videos) made from
     * the cloud copy. With [sharpen], an older small preview is made again from the file, once.
     */
    suspend fun thumbnail(entry: VaultEntry.File, sharpen: Boolean = false): ByteArray? = withContext(Dispatchers.IO) {
        val liveKeys = session.currentKeys() ?: return@withContext null
        val localKeys = VaultKeys(liveKeys.vaultKey.copyOf())
        val slot = slot()
        try {
            val stored = store.readThumbWithKind(slot, localKeys, entry.id)
            if (stored != null && (stored.second || !sharpen || entry.id in noThumb)) return@withContext stored.first
            if (entry.id in noThumb) return@withContext null
            val eligible = (entry.isImage && entry.size <= VaultThumbnails.MAX_AUTO_IMAGE_BYTES) ||
                (entry.isVideo && entry.size <= VaultThumbnails.MAX_AUTO_VIDEO_BYTES)
            if (!eligible) {
                noThumb.add(entry.id)
                return@withContext stored?.first
            }
            var result: ByteArray? = null
            thumbGate.withPermit {
                if (session.currentKeys() == null) return@withPermit
                val dir = File(session.tempDir(), "t_" + entry.id).also { it.mkdirs() }
                val tmp = File(dir, "p")
                try {
                    val ok = try {
                        FileOutputStream(tmp).use { out -> downloadAndDecrypt(localKeys, entry, out) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    if (ok && session.currentKeys() != null) {
                        result = if (entry.isImage) VaultThumbnails.fromImage { tmp.inputStream() } else VaultThumbnails.fromVideoFile(tmp.absolutePath)
                        result?.let { store.writeThumb(slot, localKeys, entry.id, it) }
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
            if (result == null) noThumb.add(entry.id)
            // Could not make a sharp one: keep showing the older preview.
            result ?: stored?.first
        } finally {
            localKeys.wipe()
        }
    }
}
