package com.awd.teledrive.gallery

import android.content.Context
import android.util.Log
import com.awd.teledrive.core.utils.FileUtils
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.ItemMarksLogic
import com.awd.teledrive.gallery.data.GalleryDao
import com.awd.teledrive.gallery.data.GalleryQueueEntity
import com.awd.teledrive.gallery.data.GalleryRemoteEntity
import com.awd.teledrive.gallery.data.GalleryStatus
import com.awd.teledrive.gallery.data.GalleryTrashEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Why the last backup pass stopped early. */
enum class GalleryStopReason {
    NONE, WAITING_FOR_WIFI, WAITING_FOR_MOBILE, WAITING_FOR_CHARGING, OFFLINE, SIGNED_OUT, NO_PERMISSION,
    PAUSED, ACCOUNT_NOT_ACTIVE, CHANNEL_UNAVAILABLE, INDEX_NOT_READY, ERROR;

    companion object {
        fun parse(name: String?): GalleryStopReason? = entries.firstOrNull { it.name == name }
    }
}

/** What a running pass is doing right now (shown in the Gallery and its settings). */
enum class GalleryPhase { IDLE, CONNECTING, PREPARING, SCANNING, UPLOADING }

data class GalleryEngineState(
    val slot: String = "",
    val running: Boolean = false,
    val phase: GalleryPhase = GalleryPhase.IDLE,
    val scanning: Boolean = false,
    val currentName: String? = null,
    val currentProgress: Float = 0f,
    val currentBytes: Long = 0L,
    val currentSize: Long = 0L,
    /** Upload speed of the current file, bytes per second (0 = not known yet). */
    val speedBps: Long = 0L,
    val doneThisRun: Int = 0,
    val failedThisRun: Int = 0,
    val lastStop: GalleryStopReason = GalleryStopReason.NONE,
    /** Short technical reason of the last problem (for example "telegram:400 CHAT_WRITE_FORBIDDEN"). */
    val lastError: String? = null,
    val lastRunAt: Long = 0L
)

/** The last finished pass of an account, kept across app restarts. */
data class GalleryLastRun(val stop: GalleryStopReason?, val error: String?, val at: Long)

/**
 * Gallery Backup: finds photos/videos in the chosen phone folders and uploads each original, byte
 * for byte, to the account's private Gallery channel. One-way only: it never deletes or changes
 * anything on the phone, and nothing done on the phone removes a cloud copy.
 *
 * Runs are per account, one at a time per account (a second request while one runs makes the
 * running pass go round once more instead of starting a parallel one).
 */
@Singleton
class GalleryBackupEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val settingsStore: GallerySettingsStore,
    private val mediaStore: GalleryMediaStore,
    private val metadata: GalleryMetadata,
    private val telegram: GalleryTelegram,
    private val network: GalleryNetwork,
    private val secureSettings: com.awd.teledrive.data.secure.SecureSettings,
    private val authRepository: dagger.Lazy<com.awd.teledrive.data.repository.AuthRepository>,
    private val cloudState: GalleryCloudState
) {
    companion object {
        private const val TAG = "GalleryBackup"
        private const val K_LAST_FULL_SCAN = "scan_last_full"
        private const val K_SCAN_SELECTION_VERSION = "scan_selection_version"
        private const val K_SCAN_SINCE_SEC = "scan_since_sec"
        private const val K_GEN_PREFIX = "scan_gen_"
        private const val K_VER_PREFIX = "scan_ver_"
        private const val K_LAST_FULL_REFRESH = "index_last_full"
        /** Per chat: newest message id read, so a quick read of Saved Messages stops there. */
        private const val K_TOP_PREFIX = "index_top_"
        /** Gallery channels that were deleted; their items are checked once more and re-queued. */
        private const val K_GONE_CHATS = "gone_chats"
        /** Saved Messages was the upload place at some point (so it is read even after a switch). */
        private const val K_SAVED_USED = "saved_used"
        private const val K_LAST_CHANNEL_LOOKUP = "channel_last_lookup"
        private const val K_INDEX_OK_PREFIX = "index_ok_"
        private const val CHANNEL_LOOKUP_EVERY_MS = 24 * 3_600_000L
        private const val K_LAST_REFRESH = "index_last"
        private const val FULL_SCAN_EVERY_MS = 24 * 3_600_000L
        private const val FULL_REFRESH_EVERY_MS = 6 * 3_600_000L
        private const val BATCH = 25
        /** Folder for the temporary copy of the original being uploaded (never the phone's own files). */
        const val STAGING_DIR = "gallery_staging"
        private const val ABORT_WIFI = "wifi"
        private const val ABORT_OFFLINE = "offline"
        private const val ABORT_ACCOUNT = "account"
        private const val ABORT_PAUSED = "paused"
        private const val ABORT_MOBILE = "mobile"
        private const val ABORT_CHARGING = "charging"
        private const val K_LAST_STOP = "status_last_stop"
        private const val K_LAST_ERROR = "status_last_error"
        private const val K_LAST_RUN_END = "status_last_run_end"
        /** How long a pass waits for Telegram to finish signing in (cold start in the background). */
        private const val AUTH_WAIT_MS = 45_000L
        /** Short pause between two uploads, so thousands of files never flood Telegram or the phone. */
        private const val ITEM_PAUSE_MS = 250L
        /** Telegram's "retry after" up to this long is waited out inside the pass. */
        private const val MAX_INLINE_FLOOD_WAIT_SEC = 300
    }

    private val runLocks = ConcurrentHashMap<String, Mutex>()
    private val scanLocks = ConcurrentHashMap<String, Mutex>()
    /** Whether the last scan per account read every storage volume (for a pass that waited on it). */
    private val lastScanComplete = ConcurrentHashMap<String, Boolean>()
    private val indexLocks = ConcurrentHashMap<String, Mutex>()
    private val presenceLocks = ConcurrentHashMap<String, Mutex>()
    private val trashLocks = ConcurrentHashMap<String, Mutex>()
    private val rerun = ConcurrentHashMap<String, AtomicBoolean>()

    private val _state = MutableStateFlow(GalleryEngineState())
    val state: StateFlow<GalleryEngineState> = _state.asStateFlow()

    private fun dao(slot: String): GalleryDao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
    private fun lock(map: ConcurrentHashMap<String, Mutex>, slot: String) = map.getOrPut(slot) { Mutex() }
    private fun clean(slot: String) = slot.ifBlank { "default" }

    fun stagingRoot(): File = File(context.noBackupFilesDir, STAGING_DIR)

    fun isRunning(slot: String): Boolean = lock(runLocks, clean(slot)).isLocked

    /** Asks a running pass to go round once more (for example after new photos appeared). */
    fun requestRerunIfRunning(slot: String): Boolean {
        val s = clean(slot)
        if (!isRunning(s)) return false
        rerun.getOrPut(s) { AtomicBoolean(false) }.set(true)
        return true
    }

    /** The last finished pass of [slot] (survives app restarts). */
    fun lastRun(slot: String): GalleryLastRun {
        val s = clean(slot)
        return GalleryLastRun(
            stop = GalleryStopReason.parse(settingsStore.getString(s, K_LAST_STOP)),
            error = settingsStore.getString(s, K_LAST_ERROR),
            at = settingsStore.getLong(s, K_LAST_RUN_END)
        )
    }

    private fun setPhase(phase: GalleryPhase) = _state.update { it.copy(phase = phase) }

    private fun noteError(error: String?) {
        if (error != null) _state.update { it.copy(lastError = error) }
    }

    /**
     * Runs one backup pass for [slot]. Returns why it stopped. [beforeUpload] is called once,
     * just before the first upload (the worker shows its notification there).
     * While another pass of the same account runs: with [waitIfBusy] this call waits for it and then
     * runs its own pass; otherwise it only asks the running pass to go round once more.
     */
    suspend fun run(slot: String, waitIfBusy: Boolean = false, beforeUpload: suspend () -> Unit = {}): GalleryStopReason = withContext(Dispatchers.IO) {
        val s = clean(slot)
        val mutex = lock(runLocks, s)
        if (!mutex.tryLock()) {
            if (!waitIfBusy) {
                rerun.getOrPut(s) { AtomicBoolean(false) }.set(true)
                return@withContext GalleryStopReason.NONE
            }
            runCatching { beforeUpload() }
            mutex.lock()
        }
        var result = GalleryStopReason.NONE
        val opTracker = com.awd.teledrive.core.diagnostics.OperationTracker(
            type = com.awd.teledrive.core.diagnostics.OpType.BACKUP,
            rawSlot = s,
            sourceKind = com.awd.teledrive.core.diagnostics.LocationKind.GALLERY,
            destKind = com.awd.teledrive.core.diagnostics.LocationKind.CHANNEL,
            context = context
        )
        var caughtErrorClass = ""
        try {
            _state.update { GalleryEngineState(slot = s, running = true, phase = GalleryPhase.CONNECTING, lastRunAt = it.lastRunAt) }
            var notified = false
            val notifyOnce: suspend () -> Unit = {
                if (!notified) {
                    notified = true
                    runCatching { beforeUpload() }
                }
            }
            do {
                rerun[s]?.set(false)
                result = pass(s, notifyOnce)
            } while (result == GalleryStopReason.NONE && rerun[s]?.getAndSet(false) == true)
        } catch (e: CancellationException) {
            opTracker.finish(
                outcome = com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL,
                cancelStage = _state.value.phase.name.lowercase()
            )
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Backup pass failed: ${e.javaClass.simpleName}")
            caughtErrorClass = e.javaClass.simpleName
            com.awd.teledrive.core.CrashLog.recordNonFatal("gallery_backup_pass", e, s)
            noteError("error:${e.javaClass.simpleName}" + (e.message?.let { ": " + it.take(80) } ?: ""))
            result = GalleryStopReason.ERROR
        } finally {
            val snap = _state.value
            val outcome = when {
                result == GalleryStopReason.ERROR -> com.awd.teledrive.core.diagnostics.OpOutcome.FAIL
                result == GalleryStopReason.PAUSED -> com.awd.teledrive.core.diagnostics.OpOutcome.CANCEL
                snap.failedThisRun > 0 -> com.awd.teledrive.core.diagnostics.OpOutcome.PARTIAL
                else -> com.awd.teledrive.core.diagnostics.OpOutcome.OK
            }
            opTracker.finish(
                outcome = outcome,
                items = snap.doneThisRun + snap.failedThisRun,
                successCount = snap.doneThisRun,
                failCount = snap.failedThisRun,
                errorClass = caughtErrorClass.ifBlank { if (result != GalleryStopReason.NONE) result.name else "" },
                failStage = if (outcome == com.awd.teledrive.core.diagnostics.OpOutcome.FAIL) snap.phase.name.lowercase() else ""
            )
            _state.update {
                it.copy(slot = s, running = false, phase = GalleryPhase.IDLE, scanning = false, currentName = null, currentProgress = 0f,
                    currentBytes = 0L, currentSize = 0L, speedBps = 0L, lastRunAt = System.currentTimeMillis())
            }
            mutex.unlock()
        }
        val error = _state.value.lastError.takeIf { result != GalleryStopReason.NONE || _state.value.failedThisRun > 0 }
        _state.update { it.copy(lastStop = result, lastError = error) }
        settingsStore.putString(s, K_LAST_STOP, result.name)
        settingsStore.putString(s, K_LAST_ERROR, error)
        settingsStore.putLong(s, K_LAST_RUN_END, System.currentTimeMillis())
        result
    }

    private suspend fun pass(slot: String, beforeUpload: suspend () -> Unit): GalleryStopReason {
        setPhase(GalleryPhase.CONNECTING)
        var settings = settingsStore.read(slot)
        if (!settings.setupDone) return GalleryStopReason.PAUSED
        // A background start in a fresh process: make sure Telegram gets its parameters and the
        // open account is known before anything is checked.
        runCatching { authRepository.get() }
        // Uploads use the account that is open in the app; other accounts wait their turn.
        if (settingsStore.activeSlot != slot) return GalleryStopReason.ACCOUNT_NOT_ACTIVE
        if (!waitUntilAuthorized(slot)) {
            noteError("telegram:not_signed_in")
            return GalleryStopReason.SIGNED_OUT
        }

        setPhase(GalleryPhase.PREPARING)
        // The Gallery trash, "deleted for good" and favourites of every phone of this account.
        runCatching { cloudState.load(slot) }.onFailure { if (it is CancellationException) throw it }
        val places = resolveLocations(slot, createChannel = settings.enabled, lookForChannel = false)
        for (id in places.indexed) {
            // A chat never read completely on this install (fresh install, reinstall, cleared data)
            // is read in full now, so items already backed up are known before anything uploads.
            val needFull = !settingsStore.getBoolean(slot, K_INDEX_OK_PREFIX + id)
            runCatching { refreshIndex(slot, id, force = needFull, cleanupStalePending = true) }
                .onFailure { if (it is CancellationException) throw it }
        }
        runCatching { handleGoneChats(slot) }.onFailure { if (it is CancellationException) throw it }
        val indexComplete = places.indexed.all { settingsStore.getBoolean(slot, K_INDEX_OK_PREFIX + it) }
        runCatching { applyCloudMarks(slot) }.onFailure { if (it is CancellationException) throw it }
        // Items 30 days in the Gallery trash are deleted from the cloud (also while backup is paused).
        runCatching { purgeTrash(slot, expiredOnly = true, indexComplete = indexComplete) }.onFailure { if (it is CancellationException) throw it }
        runCatching { checkPhonePresence(slot) }.onFailure { if (it is CancellationException) throw it }
        if (!settings.enabled) return GalleryStopReason.PAUSED
        val chatId = places.destination ?: return GalleryStopReason.CHANNEL_UNAVAILABLE
        if (mediaStore.mediaAccess() == MediaAccess.NONE) return GalleryStopReason.NO_PERMISSION
        // Never upload before every Gallery place was read completely once on this install, and
        // (with no channel known) before the chat list was searched for an older Gallery channel:
        // otherwise a reinstall would upload everything a second time.
        if (!indexReady(slot, places)) {
            noteError("index:not_ready")
            return GalleryStopReason.INDEX_NOT_READY
        }

        setPhase(GalleryPhase.SCANNING)
        val scanComplete = scan(slot, force = false)
        applyFilters(slot)
        reconcileUploading(slot)

        val dao = dao(slot)
        while (true) {
            settings = settingsStore.read(slot)
            if (!settings.enabled) return GalleryStopReason.PAUSED
            if (settingsStore.activeSlot != slot) return GalleryStopReason.ACCOUNT_NOT_ACTIVE
            val now = System.currentTimeMillis()
            val batch = when (settings.mode) {
                GalleryPolicy.FolderMode.ALL -> dao.nextBatchAll(now, GalleryPolicy.MAX_AUTOMATIC_ATTEMPTS, BATCH)
                GalleryPolicy.FolderMode.SELECTED -> {
                    if (settings.selectedBuckets.isEmpty()) emptyList()
                    else dao.nextBatchSelected(settings.selectedBuckets.toList(), now, GalleryPolicy.MAX_AUTOMATIC_ATTEMPTS, BATCH)
                }
            }
            if (batch.isEmpty()) {
                if (scanComplete) return GalleryStopReason.NONE
                noteError("scan:incomplete")
                return GalleryStopReason.ERROR
            }
            conditionStop(settings)?.let { return it }
            beforeUpload()
            setPhase(GalleryPhase.UPLOADING)
            for (row in batch) {
                val stop = processItem(slot, chatId, row)
                if (stop != GalleryStopReason.NONE) return stop
                delay(ITEM_PAUSE_MS)
            }
        }
    }

    private fun sharedWifiOnly(): Boolean = secureSettings.legacySharedWifiOnly()

    /** True when every Gallery place has been read completely at least once on this install. */
    fun indexReady(slot: String, places: GalleryPlaces): Boolean {
        val s = clean(slot)
        if (places.indexed.any { !settingsStore.getBoolean(s, K_INDEX_OK_PREFIX + it) }) return false
        // What was deleted in the Gallery (on any phone) must be known first, or it would come back.
        if (!cloudState.isLoaded(s)) return false
        val settings = settingsStore.read(s)
        if (settings.galleryChatId == 0L && settingsStore.getLong(s, K_LAST_CHANNEL_LOOKUP) == 0L) return false
        return true
    }

    /** The networks this account's Gallery Backup may use right now. */
    fun networkMode(slot: String): GalleryPolicy.NetworkMode = settingsStore.read(clean(slot)).effectiveNetworkMode(sharedWifiOnly())

    @Volatile private var chargingCache: Pair<Long, Boolean> = 0L to true

    private fun isCharging(): Boolean {
        val now = System.currentTimeMillis()
        val cached = chargingCache
        if (now - cached.first < 10_000L) return cached.second
        return network.isCharging().also { chargingCache = now to it }
    }

    /** Network and charging rules: why uploads must wait now, or null when they may go on. */
    private fun conditionStop(settings: GallerySlotSettings): GalleryStopReason? {
        when (network.decide(settings.effectiveNetworkMode(sharedWifiOnly()))) {
            GalleryPolicy.NetworkDecision.WAIT_FOR_WIFI -> return GalleryStopReason.WAITING_FOR_WIFI
            GalleryPolicy.NetworkDecision.WAIT_FOR_MOBILE -> return GalleryStopReason.WAITING_FOR_MOBILE
            GalleryPolicy.NetworkDecision.OFFLINE -> return GalleryStopReason.OFFLINE
            GalleryPolicy.NetworkDecision.ALLOWED -> Unit
        }
        if (settings.chargingOnly && !isCharging()) return GalleryStopReason.WAITING_FOR_CHARGING
        return null
    }

    /**
     * Waits (up to [AUTH_WAIT_MS]) until Telegram is signed in. In a process started in the
     * background TDLib first needs its parameters, which can take a few seconds.
     */
    private suspend fun waitUntilAuthorized(slot: String): Boolean {
        val deadline = System.currentTimeMillis() + AUTH_WAIT_MS
        while (true) {
            when (telegram.authorizationState(slot)) {
                is TdApi.AuthorizationStateReady -> return true
                // Still starting (or restarting): keep waiting.
                null, is TdApi.AuthorizationStateWaitTdlibParameters, is TdApi.AuthorizationStateClosing, is TdApi.AuthorizationStateClosed -> Unit
                // Waiting for a phone number, code or password: really signed out.
                else -> return false
            }
            if (System.currentTimeMillis() > deadline) return false
            delay(1_000L)
        }
    }

    /** Puts items left out by the media-type and "only new" filters aside, and brings back the rest. */
    suspend fun applyFilters(slot: String) {
        val s = clean(slot)
        val settings = settingsStore.read(s)
        val dao = dao(s)
        val now = System.currentTimeMillis()
        val photos = settings.mediaTypes.includes(false)
        val videos = settings.mediaTypes.includes(true)
        dao.unskipIncluded(photos, videos, settings.onlyNewSinceSec, now)
        dao.skipFiltered(photos, videos, settings.onlyNewSinceSec, now)
    }

    // ---- Gallery channel ------------------------------------------------------------------------

    /**
     * Finds the account's Gallery channel: the remembered one, else an existing one (reinstall or
     * new phone), else a new one when [create]. Returns null when it cannot be reached now.
     */
    suspend fun ensureChannel(slot: String, create: Boolean): Long? {
        val s = clean(slot)
        val stored = settingsStore.read(s).galleryChatId
        if (stored != 0L) {
            when (telegram.checkGalleryChannel(s, stored)) {
                GalleryTelegram.ChannelCheck.OK -> return stored
                // No answer now: never look for (or create) another channel because of a slow network.
                GalleryTelegram.ChannelCheck.UNKNOWN -> {
                    noteError("channel:no_answer")
                    return null
                }
                GalleryTelegram.ChannelCheck.GONE -> Unit
            }
        }
        val found = telegram.findExistingGalleryChannel(s)
        val existing = found.getOrNull()
        if (found.isSuccess && stored != 0L && existing != stored) {
            // The remembered channel is really gone (deleted or left): its items are checked again,
            // and phone items that were backed up only there are uploaded once more.
            markGone(s, stored)
            if (existing == null) settingsStore.update(s) { it.copy(galleryChatId = 0L) }
        }
        if (existing != null) {
            settingsStore.update(s) { it.copy(galleryChatId = existing) }
            return existing
        }
        // Never create a second channel when the chat list could not be read.
        if (found.isFailure) {
            noteError("channel:chat_list_unavailable")
            return null
        }
        if (!create) return null
        val created = telegram.createGalleryChannel(s)
        val id = created.getOrNull()
        if (id == null) {
            noteError("channel:create_failed " + (created.exceptionOrNull()?.message ?: "").take(80))
            return null
        }
        settingsStore.update(s) { it.copy(galleryChatId = id) }
        GalleryChannelLogoHelper.applyDefaultLogoForNewChannel(
            isNewlyCreated = true,
            chatId = id,
            prepareFile = { GalleryChannelLogoHelper.prepareDefaultLogoJpeg(context) },
            setPhoto = { chatId, file -> telegram.setChannelPhoto(s, chatId, file) },
            onWarn = { msg -> Log.w(TAG, msg) }
        )
        return id
    }

    // ---- upload places --------------------------------------------------------------------------

    /** Where this pass uploads to ([destination], null when unreachable now) and every place to read ([indexed]). */
    data class GalleryPlaces(val destination: Long?, val indexed: List<Long>)

    /**
     * New uploads go to the chosen place (Saved Messages or the Gallery channel). Items already
     * backed up stay where they are, so the other place is still read while it exists.
     */
    suspend fun resolveLocations(slot: String, createChannel: Boolean, lookForChannel: Boolean): GalleryPlaces {
        val s = clean(slot)
        val settings = settingsStore.read(s)
        val toChannel = settings.location == GalleryLocation.CHANNEL
        val indexed = LinkedHashSet<Long>()
        val channelId: Long? = if (toChannel || settings.galleryChatId != 0L) {
            ensureChannel(s, create = toChannel && createChannel)
        } else {
            val now = System.currentTimeMillis()
            val lastLookup = settingsStore.getLong(s, K_LAST_CHANNEL_LOOKUP)
            if (lookForChannel || lastLookup == 0L || now - lastLookup > CHANNEL_LOOKUP_EVERY_MS) {
                // After a reinstall: backups made to a Gallery channel earlier are found and shown again.
                val found = telegram.findExistingGalleryChannel(s)
                if (found.isSuccess) settingsStore.putLong(s, K_LAST_CHANNEL_LOOKUP, now)
                found.getOrNull()?.also { id -> settingsStore.update(s) { it.copy(galleryChatId = id) } }
            } else null
        }
        channelId?.let { indexed += it }
        // Saved Messages is always read: backups made there earlier (also before a reinstall) must
        // be known, or they would be uploaded a second time.
        val savedId: Long? = telegram.savedMessagesChatId(s)
        if (savedId != null) {
            indexed += savedId
            if (!toChannel) settingsStore.putBoolean(s, K_SAVED_USED, true)
        }
        return GalleryPlaces(if (toChannel) channelId else savedId, indexed.toList())
    }

    /** Reads every Gallery place of the account. Never uploads and never creates a channel. */
    suspend fun refreshAllLocations(slot: String, force: Boolean, cleanupStalePending: Boolean) {
        val places = resolveLocations(slot, createChannel = false, lookForChannel = force)
        for (id in places.indexed) {
            runCatching { refreshIndex(slot, id, force = force, cleanupStalePending = cleanupStalePending) }
                .onFailure { if (it is CancellationException) throw it }
        }
        handleGoneChats(slot)
    }

    private fun markGone(s: String, chatId: Long) {
        settingsStore.putStringSet(s, K_GONE_CHATS, settingsStore.getStringSet(s, K_GONE_CHATS) + chatId.toString())
    }

    /**
     * A Gallery channel was deleted: its items are forgotten, and every phone item that was backed
     * up only there goes back to the queue, so it is uploaded again to the current place. Items no
     * longer on the phone are simply marked gone by the upload step (nothing is deleted anywhere).
     */
    private suspend fun handleGoneChats(slot: String) {
        val s = clean(slot)
        val gone = settingsStore.getStringSet(s, K_GONE_CHATS)
        if (gone.isEmpty()) return
        val dao = dao(s)
        for (key in gone) {
            val chatId = key.toLongOrNull() ?: continue
            lock(indexLocks, s).withLock { dao.deleteRemoteChat(chatId) }
            requeueWithoutCloudCopy(dao, dao.getDoneInChat(chatId), cloudState.marks(s))
        }
        settingsStore.putStringSet(s, K_GONE_CHATS, settingsStore.getStringSet(s, K_GONE_CHATS) - gone)
    }

    /**
     * Items recorded as backed up whose cloud copy is gone: point them at another complete copy with
     * the same bytes if one exists, otherwise put them back in the queue (uploaded again if the file
     * is still on the phone, marked gone otherwise). Returns how many were re-queued.
     */
    private suspend fun requeueWithoutCloudCopy(dao: GalleryDao, rows: List<GalleryQueueEntity>, marks: Map<String, ItemMarks>): Int {
        val now = System.currentTimeMillis()
        var requeued = 0
        for (row in rows) {
            val sha = row.sha256
            if (sha != null && (dao.trashCount(sha) > 0 || deletedInGallery(marks, sha, row.sizeBytes))) {
                // Deleted in TeleNest (waiting in the trash) and now also gone from Telegram: never upload again.
                dao.upsertQueue(row.copy(status = GalleryStatus.REMOVED, remoteChatId = 0L, remoteMessageIds = null, updatedAt = now))
                continue
            }
            val copy = if (sha != null) completeCopy(dao, sha, row.sizeBytes) else null
            if (copy == null) requeued++
            dao.upsertQueue(
                if (copy != null) {
                    row.copy(remoteChatId = copy.first, remoteMessageIds = copy.second.joinToString(","), updatedAt = now)
                } else {
                    row.copy(status = GalleryStatus.PENDING, attempts = 0, nextAttemptAt = 0L, lastError = null, remoteChatId = 0L, remoteMessageIds = null, updatedAt = now)
                }
            )
        }
        return requeued
    }

    // ---- cloud index ----------------------------------------------------------------------------

    /**
     * Brings the local list of Gallery items in line with the channel. A full read (every 6 h, or
     * when [force]) also drops items deleted in Telegram; otherwise only new messages are read.
     * [cleanupStalePending] removes unfinished sends left by a previous app process (only safe while
     * no upload of this account is running).
     */
    suspend fun refreshIndex(slot: String, chatId: Long, force: Boolean, cleanupStalePending: Boolean): Boolean {
        val s = clean(slot)
        return lock(indexLocks, s).withLock {
            val dao = dao(s)
            val now = System.currentTimeMillis()
            val fullKey = K_LAST_FULL_REFRESH + "_" + chatId
            val topKey = K_TOP_PREFIX + chatId
            val full = force || now - settingsStore.getLong(s, fullKey) > FULL_REFRESH_EVERY_MS
            val refreshId = now
            // Saved Messages (a private chat, positive id) also holds the user's own messages, Drive
            // and Vault files: a quick read stops at the newest message seen last time.
            val sharedChat = chatId > 0L
            val lastTop = settingsStore.getLong(s, topKey)
            val known = if (full || sharedChat) emptySet() else dao.getRemoteIds(chatId).toHashSet()
            val stalePending = ArrayList<Long>()
            var newestSeen = 0L
            var reachedOld = false
            val complete = telegram.readHistory(s, chatId) { messages ->
                val rows = ArrayList<GalleryRemoteEntity>(messages.size)
                var allKnown = true
                for (m in messages) {
                    if (m.sendingState != null) {
                        // Only our own unfinished Gallery sends are ever cleaned up.
                        if (isGalleryMessage(m)) stalePending += m.id
                        continue
                    }
                    if (m.id > newestSeen) newestSeen = m.id
                    if (lastTop > 0L && m.id <= lastTop) reachedOld = true
                    if (m.id !in known) allKnown = false
                    toRemote(chatId, m, refreshId)?.let { rows += it }
                }
                if (rows.isNotEmpty()) dao.upsertRemote(rows)
                if (full) true else if (sharedChat) !reachedOld else !allKnown
            }
            if (full && complete) {
                dao.deleteRemoteNotSeen(chatId, refreshId)
                settingsStore.putLong(s, fullKey, now)
                settingsStore.putBoolean(s, K_INDEX_OK_PREFIX + chatId, true)
                // Backups deleted outside TeleNest must not stay "backed up" (they would vanish
                // from the grid and never upload again). Rows finished after this read started
                // are skipped: their messages may simply not have been read yet.
                val indexed = dao.getRemoteIds(chatId).toHashSet()
                val missing = dao.getDoneInChat(chatId).filter {
                    it.updatedAt < refreshId && GalleryPolicy.cloudCopyMissing(it.remoteMessageIds, indexed)
                }
                if (missing.isNotEmpty()) {
                    val n = requeueWithoutCloudCopy(dao, missing, cloudState.marks(s))
                    Log.i(TAG, "refresh: ${missing.size} backed-up item(s) missing in chat $chatId, $n re-queued")
                }
            }
            if ((complete || reachedOld) && newestSeen > lastTop) settingsStore.putLong(s, topKey, newestSeen)
            if (cleanupStalePending && stalePending.isNotEmpty() && !hasActiveUpload(s)) {
                telegram.deleteMessages(s, chatId, stalePending)
            }
            settingsStore.putLong(s, K_LAST_REFRESH, now)
            complete
        }
    }

    @Volatile private var activeUploadSlot: String? = null
    private fun hasActiveUpload(slot: String) = activeUploadSlot == slot

    fun lastIndexRefresh(slot: String): Long = settingsStore.getLong(clean(slot), K_LAST_REFRESH)

    private fun isGalleryMessage(m: TdApi.Message): Boolean {
        val caption = (m.content as? TdApi.MessageDocument)?.caption?.text ?: return false
        return GalleryTag.parse(caption) != null
    }

    /** Turns one channel message into a Gallery index row (null for anything that is not a Gallery item). */
    internal fun toRemote(chatId: Long, m: TdApi.Message, refreshId: Long): GalleryRemoteEntity? {
        val content = m.content as? TdApi.MessageDocument ?: return null
        val caption = content.caption?.text ?: return null
        val tag = GalleryTag.parse(caption) ?: return null
        val doc = content.document
        val file = doc.document
        val mime = tag.mimeType ?: doc.mimeType.ifBlank { FileUtils.getMimeType(doc.fileName) }
        val name = GalleryTag.strip(caption).ifBlank { doc.fileName }
        val partSize = if (file.size > 0) file.size else file.expectedSize
        val thumbFile = doc.thumbnail?.file
        return GalleryRemoteEntity(
            chatId = chatId,
            messageId = m.id,
            telegramFileId = file.id,
            remoteUniqueId = file.remote.uniqueId.takeIf { it.isNotEmpty() },
            thumbnailFileId = thumbFile?.id,
            thumbnailPath = thumbFile?.takeIf { it.local.isDownloadingCompleted }?.local?.path?.takeIf { it.isNotEmpty() },
            localPath = file.local.path.takeIf { file.local.isDownloadingCompleted && it.isNotEmpty() },
            displayName = name,
            mimeType = mime,
            partSize = partSize,
            byteLength = if (tag.byteLength > 0) tag.byteLength else partSize,
            sha256 = tag.sha256,
            isVideo = mime.startsWith("video/"),
            captureSource = tag.capture.source.code,
            captureLocalMs = tag.capture.localWallClockMs,
            captureOffsetMin = tag.capture.offsetMinutes,
            captureInstantMs = tag.capture.instantMs,
            fileModifiedMs = tag.fileModifiedMs,
            partIndex = tag.partIndex,
            partCount = tag.partCount,
            groupId = tag.groupId,
            uploadedAt = m.date.toLong() * 1000L,
            lastSeenRefresh = refreshId,
            cameraModel = tag.camera,
            deviceModel = tag.device,
            folderName = tag.folder
        )
    }

    /**
     * A complete cloud copy with this content in any Gallery place: its chat and message ids in
     * part order, or null.
     */
    private suspend fun completeCopy(dao: GalleryDao, sha: String, length: Long): Pair<Long, List<Long>>? {
        val rows = dao.findRemoteBySha(sha).filter { it.byteLength == length }
        if (rows.isEmpty()) return null
        rows.firstOrNull { it.partCount == 1 }?.let { return it.chatId to listOf(it.messageId) }
        return rows.filter { it.groupId != null }.groupBy { it.chatId to it.groupId }.values.firstNotNullOfOrNull { parts ->
            val n = parts.first().partCount
            val byIndex = parts.associateBy { it.partIndex }
            if ((0 until n).all { byIndex.containsKey(it) }) parts.first().chatId to (0 until n).map { byIndex.getValue(it).messageId } else null
        }
    }

    /** Outcome of checking Telegram for an existing backup copy by SHA-256 (#28). */
    enum class ServerSearchOutcome { FOUND, NOT_FOUND, UNKNOWN }

    /**
     * Searches every Gallery place on Telegram's side for messages whose caption carries [sha], adds
     * what it finds to the index, and distinguishes a confirmed miss ([ServerSearchOutcome.NOT_FOUND])
     * from a failed/timed-out search ([ServerSearchOutcome.UNKNOWN]) so network errors never trigger
     * blind duplicate uploads (#28).
     */
    private suspend fun findCopyOnServer(slot: String, sha: String, length: Long): ServerSearchOutcome {
        val s = clean(slot)
        val settings = settingsStore.read(s)
        val chats = LinkedHashSet<Long>()
        telegram.savedMessagesChatId(s)?.let { chats += it }
        if (settings.galleryChatId != 0L) chats += settings.galleryChatId
        if (chats.isEmpty()) return ServerSearchOutcome.UNKNOWN
        var found = false
        var anyUnknown = false
        val refreshId = System.currentTimeMillis()
        for (chatId in chats) {
            val result = try {
                telegram.searchByText(s, chatId, sha)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                GalleryTelegram.SearchResult.Unknown(e.message ?: e.javaClass.simpleName)
            }
            when (result) {
                is GalleryTelegram.SearchResult.Found -> {
                    val rows = result.messages.mapNotNull { toRemote(chatId, it, refreshId) }
                        .filter { it.sha256 == sha && it.byteLength == length }
                    if (rows.isNotEmpty()) {
                        lock(indexLocks, s).withLock { dao(s).upsertRemote(rows) }
                        found = true
                    }
                }
                GalleryTelegram.SearchResult.NotFound -> Unit
                is GalleryTelegram.SearchResult.Unknown -> anyUnknown = true
            }
        }
        return when {
            found -> ServerSearchOutcome.FOUND
            anyUnknown -> ServerSearchOutcome.UNKNOWN
            else -> ServerSearchOutcome.NOT_FOUND
        }
    }

    // ---- duplicate copies -----------------------------------------------------------------------

    /** Extra cloud copies found: [files] files have [messages] messages too many, using [bytes]. */
    data class DuplicatePlan(val files: Int, val messages: List<Pair<Long, Long>>, val bytes: Long)

    /**
     * Reads every Gallery place completely and works out which messages are extra copies of a file
     * that already has an older complete copy. Null when the cloud could not be read completely.
     */
    suspend fun findDuplicates(slot: String): DuplicatePlan? = withContext(Dispatchers.IO) {
        val s = clean(slot)
        if (!cloudState.isLoaded(s)) runCatching { cloudState.load(s) }.onFailure { if (it is CancellationException) throw it }
        val places = resolveLocations(s, createChannel = false, lookForChannel = true)
        var complete = true
        for (id in places.indexed) {
            val ok = runCatching { refreshIndex(s, id, force = true, cleanupStalePending = false) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            if (!ok) complete = false
        }
        if (!complete || !indexReady(s, places)) return@withContext null
        val rows = dao(s).getAllRemoteWithSha()
        val parts = rows.mapNotNull { r ->
            val sha = r.sha256 ?: return@mapNotNull null
            GalleryPolicy.CopyPart(r.chatId, r.messageId, sha, r.byteLength, r.partIndex, r.partCount, r.groupId, r.uploadedAt)
        }
        val plan = GalleryPolicy.duplicateMessages(parts)
        val keys = plan.toHashSet()
        val extra = rows.filter { (it.chatId to it.messageId) in keys }
        DuplicatePlan(
            files = extra.mapNotNull { it.sha256 }.distinct().size,
            messages = plan,
            bytes = extra.sumOf { it.partSize }
        )
    }

    /**
     * Deletes the extra copies of [plan] from Telegram (the oldest complete copy of every file
     * stays) and points backed-up items at the copy that stays. Null while a backup pass is running.
     */
    suspend fun removeDuplicates(slot: String, plan: DuplicatePlan): Int? = withContext(Dispatchers.IO) {
        val s = clean(slot)
        val runLock = lock(runLocks, s)
        if (!runLock.tryLock()) return@withContext null
        try {
            val dao = dao(s)
            val shas = HashSet<Pair<String, Long>>()
            var deleted = 0
            for ((chatId, ids) in plan.messages.groupBy({ it.first }, { it.second })) {
                for (chunk in ids.chunked(100)) {
                    // Only copies Telegram confirmed as deleted leave the index and are counted.
                    val gone = telegram.deleteMessages(s, chatId, chunk).toList()
                    if (gone.isEmpty()) continue
                    gone.forEach { id -> dao.getRemote(chatId, id)?.let { r -> r.sha256?.let { shas += it to r.byteLength } } }
                    lock(indexLocks, s).withLock { dao.deleteRemote(chatId, gone) }
                    deleted += gone.size
                }
            }
            // Items recorded as backed up by a copy that was just removed now point at the one that stays.
            val now = System.currentTimeMillis()
            for ((sha, length) in shas) {
                val keep = completeCopy(dao, sha, length) ?: continue
                for (row in dao.getDoneBySha(sha)) {
                    val ids = keep.second.joinToString(",")
                    if (row.remoteChatId != keep.first || row.remoteMessageIds != ids) {
                        dao.upsertQueue(row.copy(remoteChatId = keep.first, remoteMessageIds = ids, updatedAt = now))
                    }
                }
            }
            deleted
        } finally {
            runLock.unlock()
        }
    }

    /** After a crash or restart: items left "uploading" are either already in the cloud or go back to the queue. */
    private suspend fun reconcileUploading(slot: String) {
        val dao = dao(slot)
        for (row in dao.getUploading()) {
            val sha = row.sha256
            val done = if (sha != null) completeCopy(dao, sha, row.sizeBytes) else null
            dao.upsertQueue(
                if (done != null) {
                    row.copy(status = GalleryStatus.DONE, remoteChatId = done.first, remoteMessageIds = done.second.joinToString(","), uploadedAt = System.currentTimeMillis(), lastError = null, updatedAt = System.currentTimeMillis())
                } else {
                    row.copy(status = GalleryStatus.PENDING, updatedAt = System.currentTimeMillis())
                }
            )
        }
    }

    // ---- is the file on the phone right now ---------------------------------------------------

    /**
     * Marks every queue row as on the phone or not, from one light id query per volume and type.
     * A file deleted on the phone, or moved to the phone's trash, is hidden from the Gallery grid
     * at once (its cloud backup stays and is shown from the cloud). Nothing is deleted anywhere.
     * Needs full media access; with "selected photos only" nothing is changed.
     */
    suspend fun checkPhonePresence(slot: String): Boolean = withContext(Dispatchers.IO) {
        val s = clean(slot)
        val mutex = lock(presenceLocks, s)
        if (!mutex.tryLock()) return@withContext false
        try {
            if (!settingsStore.read(s).setupDone || (!mediaStore.hasFullAccessFor(false) && !mediaStore.hasFullAccessFor(true))) return@withContext false
            val dao = dao(s)
            val volumes = mediaStore.volumes()
            var changed = 0
            for (volume in volumes) {
                for (video in listOf(false, true)) {
                    val present = mediaStore.presentIds(volume, video) ?: continue
                    val rows = dao.presenceRows(volume, video)
                    if (rows.isEmpty()) continue
                    if (!GalleryPolicy.presenceAnswerTrusted(present.size, rows.count { it.onPhone })) continue
                    val (left, back) = GalleryPolicy.presenceChanges(rows, present, { it.mediaId }, { it.onPhone })
                    left.map { it.sourceKey }.chunked(500).forEach { dao.setOnPhone(it, false) }
                    back.map { it.sourceKey }.chunked(500).forEach { dao.setOnPhone(it, true) }
                    changed += left.size + back.size
                }
            }
            changed += dao.markUnmountedVolumes(volumes)
            if (changed > 0) Log.i(TAG, "presence: $changed item(s) changed")
            true
        } finally {
            mutex.unlock()
        }
    }

    // ---- Gallery trash --------------------------------------------------------------------------

    /**
     * Deletes from Telegram every copy (every place, every part) of the backup with these bytes, or
     * only the one message group when [sha] is unknown. True when no copy is left in the index.
     */
    suspend fun deleteCloudCopies(slot: String, sha: String?, byteLength: Long, chatId: Long, messageId: Long): Boolean {
        val s = clean(slot)
        val dao = dao(s)
        val heads = if (sha != null) dao.findRemoteBySha(sha).filter { byteLength <= 0 || it.byteLength == byteLength } else emptyList()
        val start = heads.ifEmpty { listOfNotNull(dao.getRemote(chatId, messageId)) }
        val copies = LinkedHashMap<Pair<Long, Long>, GalleryRemoteEntity>()
        for (r in start) {
            val group = r.groupId
            val parts = if (r.partCount > 1 && group != null) dao.getGroupParts(r.chatId, group) else listOf(r)
            parts.forEach { copies[it.chatId to it.messageId] = it }
        }
        var allOk = true
        copies.values.groupBy { it.chatId }.forEach { (chat, list) ->
            list.map { it.messageId }.chunked(100).forEach { ids ->
                val result = telegram.send(s, TdApi.DeleteMessages(chat, ids.toLongArray(), true))
                if (result is TdApi.Ok) lock(indexLocks, s).withLock { dao.deleteRemote(chat, ids) } else allOk = false
            }
        }
        return allOk
    }

    /**
     * Deletes trashed items from the cloud: those 30 days old ([expiredOnly]), or [only] these.
     * The phone files stay; their rows become [GalleryStatus.REMOVED] first (hidden, never backed
     * up again, listed under "Backup stopped"). An item whose delete failed stays in the trash and
     * is tried again next time. Returns how many items were deleted.
     *
     * Nothing is deleted before the account's Gallery state was read from the cloud in this app run
     * (a fresh install must first learn what another phone restored), and trash entries whose
     * backup is gone are only dropped when every Gallery place was read completely ([indexComplete]).
     */
    suspend fun purgeTrash(slot: String, expiredOnly: Boolean, only: List<GalleryTrashEntity>? = null, indexComplete: Boolean = false): Int = withContext(Dispatchers.IO) {
        val s = clean(slot)
        if (!cloudState.isLoaded(s)) {
            runCatching { cloudState.load(s) }.onFailure { if (it is CancellationException) throw it }
            if (!cloudState.isLoaded(s)) return@withContext 0
        }
        lock(trashLocks, s).withLock {
            val dao = dao(s)
            val now = System.currentTimeMillis()
            val marks = cloudState.marks(s)
            if (indexComplete) {
                // Items whose backup is already gone from the cloud (deleted in Telegram) leave the
                // trash at once; their phone files go to the "Backup stopped" list.
                for (t in dao.getTrash()) {
                    val sha = t.sha256
                    val anyCopy = (sha != null && dao.findRemoteBySha(sha).any { t.byteLength <= 0 || it.byteLength == t.byteLength }) ||
                        dao.getRemote(t.chatId, t.messageId) != null
                    if (!anyCopy) {
                        sha?.let { dao.markRemovedBySha(it, now) }
                        dao.deleteTrash(t.chatId, t.messageId)
                    }
                }
            }
            val cutoff = now - GalleryPolicy.TRASH_KEEP_MS
            val due = only ?: dao.getTrash().filter { t ->
                if (!expiredOnly) return@filter true
                val m = t.sha256?.let { marks[ItemMarksLogic.galleryKey(it, t.byteLength)] }
                when {
                    m == null -> t.trashedAt <= cutoff
                    // Deleted for good on another phone: this phone's copies go too.
                    ItemMarksLogic.isPurged(m) -> true
                    else -> ItemMarksLogic.autoDeleteDue(m, cutoff)
                }
            }
            if (due.isEmpty()) return@withLock 0
            if (!telegram.isAuthorized(s)) return@withLock 0
            var deleted = 0
            for (t in due) {
                // Before the messages go: a full index read in between must not re-queue the item.
                t.sha256?.let { dao.markRemovedBySha(it, now) }
                if (deleteCloudCopies(s, t.sha256, t.byteLength, t.chatId, t.messageId)) {
                    dao.deleteTrash(t.chatId, t.messageId)
                    t.sha256?.let { sha ->
                        val key = ItemMarksLogic.galleryKey(sha, t.byteLength)
                        cloudState.change(s) { it[key] = ItemMarksLogic.purged(it[key], System.currentTimeMillis()) }
                    }
                    deleted++
                }
            }
            if (deleted > 0) Log.i(TAG, "trash: $deleted item(s) deleted from the cloud")
            deleted
        }
    }

    /** True when the user deleted these bytes in the Gallery (on any phone): in the trash or deleted for good. */
    private fun deletedInGallery(marks: Map<String, ItemMarks>, sha: String, length: Long): Boolean {
        val m = marks[ItemMarksLogic.galleryKey(sha, length)] ?: return false
        return ItemMarksLogic.isTrashed(m) || ItemMarksLogic.isPurged(m)
    }

    /**
     * Brings this phone's Gallery database in line with the account's Gallery state in the cloud
     * (written by every phone): items in the trash, items deleted for good, restores and
     * "back up again". Also takes over, once, what older versions kept only on this phone.
     */
    suspend fun applyCloudMarks(slot: String): Unit = withContext(Dispatchers.IO) {
        val s = clean(slot)
        if (!cloudState.isLoaded(s)) return@withContext
        lock(trashLocks, s).withLock {
            val dao = dao(s)
            migrateLocalTrashOnce(s, dao)
            val now = System.currentTimeMillis()
            val trashedShas = dao.getTrash().mapNotNull { it.sha256 }.toHashSet()
            for ((key, m) in cloudState.marks(s)) {
                val sep = key.lastIndexOf(':')
                if (sep <= 0) continue
                val sha = key.substring(0, sep)
                val length = key.substring(sep + 1).toLongOrNull() ?: continue
                when {
                    ItemMarksLogic.isTrashed(m) -> {
                        // In the trash on another phone (or before a reinstall): hidden here too.
                        if (sha !in trashedShas) {
                            val head = dao.findRemoteBySha(sha).firstOrNull { it.partIndex == 0 && it.byteLength == length }
                            if (head != null) {
                                dao.upsertTrash(listOf(GalleryTrashEntity(head.chatId, head.messageId, sha, length, head.displayName, head.isVideo, m.tr)))
                                trashedShas += sha
                            }
                        }
                    }
                    ItemMarksLogic.isPurged(m) -> {
                        // Deleted for good: phone copies are never backed up again ("Backup stopped").
                        // A copy that is still (or again) in the cloud is left as it is.
                        if (dao.findRemoteBySha(sha).none { it.byteLength == length }) dao.markRemovedByShaIfActive(sha, now)
                    }
                    m.un > 0L -> {
                        // Restored or "back up again" on another phone after it was deleted.
                        if (sha in trashedShas) {
                            dao.deleteTrashBySha(sha)
                            trashedShas -= sha
                        }
                        dao.unremoveByShaBefore(sha, m.un, now)
                    }
                }
            }
        }
    }

    /**
     * 3.11.0: the Gallery trash and "deleted for good" lived only in this phone's database. They are
     * written to the cloud state once, so they survive a reinstall and reach the other phones.
     */
    private suspend fun migrateLocalTrashOnce(s: String, dao: GalleryDao) {
        val doneKey = "cloud_state_migrated_v1"
        if (settingsStore.getBoolean(s, doneKey)) return
        val trash = dao.getTrash().filter { it.sha256 != null }
        val removed = dao.getRemovedWithSha()
        if (trash.isNotEmpty() || removed.isNotEmpty()) {
            cloudState.change(s) { marks ->
                for (t in trash) {
                    val key = ItemMarksLogic.galleryKey(t.sha256!!, t.byteLength)
                    val m = marks[key]
                    // Never undo a newer restore from another phone.
                    if (m == null || (m.tr == 0L && m.un < t.trashedAt)) marks[key] = (m ?: ItemMarks()).copy(tr = t.trashedAt)
                }
                for (r in removed) {
                    val key = ItemMarksLogic.galleryKey(r.sha256!!, r.sizeBytes)
                    val m = marks[key]
                    if (m == null || (m.pg == 0L && m.un < r.updatedAt && m.tr == 0L)) marks[key] = (m ?: ItemMarks()).copy(pg = r.updatedAt)
                }
            }
        }
        settingsStore.putBoolean(s, doneKey, true)
    }

    /**
     * Reads a phone photo/video (the original bytes, as they would be backed up) and returns its
     * SHA-256 and length, or null when it cannot be read now.
     */
    suspend fun hashPhoneItem(volume: String, mediaId: Long, isVideo: Boolean): Pair<String, Long>? = withContext(Dispatchers.IO) {
        val item = mediaStore.lookup(volume, mediaId, isVideo) ?: return@withContext null
        val input = runCatching { mediaStore.openOriginal(item) }.getOrNull() ?: return@withContext null
        try {
            input.use { stream ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(256 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    total += read
                }
                if (total == 0L) null else digest.digest().joinToString("") { "%02x".format(it) } to total
            }
        } catch (e: IOException) {
            null
        }
    }

    // ---- phone scan ---------------------------------------------------------------------------

    /**
     * Adds new and changed photos/videos of the chosen folders to the queue. Reads only what changed
     * since the last scan; reads everything once a day, after the folder choice changed, or when
     * the phone rebuilt its media database.
     */
    suspend fun scan(slot: String, force: Boolean): Boolean = withContext(Dispatchers.IO) {
        val s = clean(slot)
        val mutex = lock(scanLocks, s)
        if (!mutex.tryLock()) {
            // Another scan of this account is running (Gallery opened, new photo noticed): wait
            // for it and use its result instead of reporting a failed scan.
            mutex.withLock { }
            return@withContext lastScanComplete[s] ?: false
        }
        var complete = false
        try {
            _state.update { if (it.slot == s) it.copy(scanning = true) else it }
            val settings = settingsStore.read(s)
            if (!settings.setupDone || mediaStore.mediaAccess() == MediaAccess.NONE) return@withContext false
            val selection = settings.selection
            if (selection.isEmpty) { complete = true; return@withContext true }
            val dao = dao(s)
            val now = System.currentTimeMillis()
            val volumes = mediaStore.volumes()
            val versionsChanged = volumes.any { v -> settingsStore.getString(s, K_VER_PREFIX + v) != mediaStore.version(v) }
            val full = force ||
                // Empty queue (new database, schema reset, or settings restored without it).
                dao.queueSize() == 0 ||
                settingsStore.getInt(s, K_SCAN_SELECTION_VERSION) != settings.selectionVersion ||
                now - settingsStore.getLong(s, K_LAST_FULL_SCAN) > FULL_SCAN_EVERY_MS ||
                versionsChanged
            val scanId = now
            val sinceSec = if (full) 0L else settingsStore.getLong(s, K_SCAN_SINCE_SEC)
            val okVolumes = ArrayList<String>()
            for (volume in volumes) {
                val genBefore = mediaStore.generation(volume)
                val sinceGen = if (full) 0L else settingsStore.getLong(s, K_GEN_PREFIX + volume)
                val buffer = ArrayList<PhoneMedia>(256)
                val ok = mediaStore.scan(volume, sinceGen, if (sinceGen > 0L) 0L else sinceSec) { item ->
                    if (selection.includes(item.bucketKey)) {
                        buffer += item
                        if (buffer.size >= 400) {
                            // Called from a plain callback: flush synchronously on this IO thread.
                            kotlinx.coroutines.runBlocking { mergeIntoQueue(dao, buffer, scanId) }
                            buffer.clear()
                        }
                    }
                }
                if (buffer.isNotEmpty()) mergeIntoQueue(dao, buffer, scanId)
                if (ok) {
                    okVolumes += volume
                    settingsStore.putLong(s, K_GEN_PREFIX + volume, genBefore)
                    settingsStore.putString(s, K_VER_PREFIX + volume, mediaStore.version(volume))
                }
            }
            if (full && okVolumes.isNotEmpty()) {
                // Items that left the phone before they were uploaded. Cloud copies are never touched.
                dao.markUnseenGone(scanId, okVolumes, now)
                dao.markUnseenRemovedGone(scanId, okVolumes, now)
                if (okVolumes.size == volumes.size) {
                    settingsStore.putLong(s, K_LAST_FULL_SCAN, now)
                    settingsStore.putInt(s, K_SCAN_SELECTION_VERSION, settings.selectionVersion)
                }
            }
            if (okVolumes.size == volumes.size) settingsStore.putLong(s, K_SCAN_SINCE_SEC, now / 1000 - 10)
            applyFilters(s)
            complete = okVolumes.size == volumes.size
            complete
        } finally {
            lastScanComplete[s] = complete
            _state.update { if (it.slot == s) it.copy(scanning = false) else it }
            mutex.unlock()
        }
    }

    private suspend fun mergeIntoQueue(dao: GalleryDao, items: List<PhoneMedia>, scanId: Long) {
        if (items.isEmpty()) return
        val existing = dao.getQueueItems(items.map { it.sourceKey }).associateBy { it.sourceKey }
        val now = System.currentTimeMillis()
        val out = items.map { m ->
            val ex = existing[m.sourceKey]
            val fresh = GalleryQueueEntity(
                sourceKey = m.sourceKey,
                volumeName = m.volumeName,
                mediaId = m.mediaId,
                isVideo = m.isVideo,
                bucketKey = m.bucketKey,
                bucketName = m.bucketName,
                relativePath = m.relativePath,
                displayName = m.displayName,
                mimeType = m.mimeType,
                sizeBytes = m.sizeBytes,
                dateTakenMs = m.dateTakenMs,
                dateModifiedSec = m.dateModifiedSec,
                dateAddedSec = m.dateAddedSec,
                updatedAt = now,
                lastSeenScan = scanId
            )
            when {
                ex == null -> fresh
                ex.status == GalleryStatus.GONE -> fresh
                // Its cloud copy was deleted by the user: back on the phone, but still never uploaded.
                ex.status == GalleryStatus.REMOVED_GONE -> ex.copy(status = GalleryStatus.REMOVED, displayName = m.displayName, lastSeenScan = scanId, updatedAt = now, onPhone = true)
                // Edited on the phone: back up the new version too (the old cloud copy stays).
                ex.status == GalleryStatus.DONE && (ex.sizeBytes != m.sizeBytes || ex.dateModifiedSec != m.dateModifiedSec) -> fresh
                else -> ex.copy(
                    bucketKey = m.bucketKey,
                    bucketName = m.bucketName,
                    relativePath = m.relativePath,
                    displayName = m.displayName,
                    mimeType = m.mimeType,
                    sizeBytes = if (ex.status == GalleryStatus.DONE) ex.sizeBytes else m.sizeBytes,
                    dateTakenMs = m.dateTakenMs,
                    dateModifiedSec = if (ex.status == GalleryStatus.DONE) ex.dateModifiedSec else m.dateModifiedSec,
                    lastSeenScan = scanId,
                    onPhone = true
                )
            }
        }
        dao.upsertQueueItems(out)
    }

    // ---- one item -----------------------------------------------------------------------------

    private suspend fun processItem(slot: String, chatId: Long, row: GalleryQueueEntity): GalleryStopReason {
        val dao = dao(slot)
        val now = System.currentTimeMillis()
        val item = mediaStore.lookup(row.volumeName, row.mediaId, row.isVideo)
        if (item == null) {
            dao.upsertQueue(row.copy(status = GalleryStatus.GONE, onPhone = false, updatedAt = now))
            return GalleryStopReason.NONE
        }
        if (!mediaStore.hasOriginalAccess()) {
            dao.upsertQueue(row.copy(status = GalleryStatus.BLOCKED_ORIGINAL, lastError = "original_access", updatedAt = now))
            return GalleryStopReason.NONE
        }
        val root = stagingRoot().apply { mkdirs() }
        if (root.usableSpace < GalleryPolicy.requiredStagingBytes(item.sizeBytes)) {
            return fail(dao, row, "no_space", null)
        }
        val stage = File(root, sha1(row.sourceKey)).apply { deleteRecursively(); mkdirs() }
        _state.update { it.copy(currentName = item.displayName, currentProgress = 0f, currentBytes = 0L, currentSize = item.sizeBytes, speedBps = 0L) }
        activeUploadSlot = slot
        try {
            // 1. Copy the original byte for byte, hashing it on the way.
            val stagedOrNull: Staged? = try {
                stageOriginal(item, stage)
            } catch (e: IOException) {
                return fail(dao, row, "read_failed", null)
            }
            if (stagedOrNull == null) {
                dao.upsertQueue(row.copy(status = GalleryStatus.BLOCKED_ORIGINAL, lastError = "original_unavailable", updatedAt = now))
                return GalleryStopReason.NONE
            }
            val staged: Staged = stagedOrNull
            if (item.sizeBytes > 0L && staged.length != item.sizeBytes) {
                // The file changed while it was read (still being saved, or edited). Try again later.
                return fail(dao, row, "changed_while_reading", null)
            }

            // 2a. The user deleted these bytes in the Gallery (in the trash, or already deleted from
            // the cloud): never upload them again. Restoring from the trash queues them again.
            val mark = cloudState.marks(slot)[ItemMarksLogic.galleryKey(staged.sha256, staged.length)]
            if (dao.removedCount(staged.sha256) > 0 || dao.trashCount(staged.sha256) > 0 || ItemMarksLogic.isTrashed(mark) ||
                (ItemMarksLogic.isPurged(mark) && completeCopy(dao, staged.sha256, staged.length) == null)
            ) {
                dao.upsertQueue(row.copy(status = GalleryStatus.REMOVED, sha256 = staged.sha256, lastError = null, updatedAt = System.currentTimeMillis()))
                return GalleryStopReason.NONE
            }

            // 2. Already in the cloud (same bytes)? Then only record it.
            completeCopy(dao, staged.sha256, staged.length)?.let { (copyChat, ids) ->
                dao.upsertQueue(row.copy(status = GalleryStatus.DONE, sha256 = staged.sha256, remoteChatId = copyChat, remoteMessageIds = ids.joinToString(","), uploadedAt = System.currentTimeMillis(), lastError = null, updatedAt = System.currentTimeMillis()))
                return GalleryStopReason.NONE
            }

            // 2b. Not in the local index: ask Telegram itself (search by the file's SHA-256 in every
            // Gallery place) so a copy that the index missed is never uploaded a second time.
            val serverOutcome = findCopyOnServer(slot, staged.sha256, staged.length)
            val completeAfterSearch = if (serverOutcome == ServerSearchOutcome.FOUND) completeCopy(dao, staged.sha256, staged.length) else null
            when (GalleryServerDedupDecision.decide(serverOutcome, hasCompleteCopy = completeAfterSearch != null)) {
                GalleryServerDedupDecision.Action.MARK_DONE -> {
                    val (copyChat, ids) = completeAfterSearch!!
                    dao.upsertQueue(row.copy(status = GalleryStatus.DONE, sha256 = staged.sha256, remoteChatId = copyChat, remoteMessageIds = ids.joinToString(","), uploadedAt = System.currentTimeMillis(), lastError = null, updatedAt = System.currentTimeMillis()))
                    return GalleryStopReason.NONE
                }
                GalleryServerDedupDecision.Action.DEFER_RETRY -> {
                    // Search failed/timed out: keep PENDING with a later retry without incrementing attempts (#28).
                    val retryNow = System.currentTimeMillis()
                    dao.upsertQueue(
                        row.copy(
                            status = GalleryStatus.PENDING,
                            sha256 = staged.sha256,
                            nextAttemptAt = retryNow + 5 * 60_000L,
                            lastError = "server_search_unknown",
                            updatedAt = retryNow
                        )
                    )
                    return GalleryStopReason.NONE
                }
                GalleryServerDedupDecision.Action.UPLOAD -> Unit
            }

            // 3. Capture date and preview (from the copy, never from upload time).
            val single = staged.parts.size == 1
            val capture = metadata.readCapture(item, if (single) staged.parts[0] else null)
            val camera = metadata.readCamera(item, if (single) staged.parts[0] else null)
            val device = GalleryMetadata.thisDevice()
            val thumbFile = File(stage, "thumb.jpg")
            val thumbSize = metadata.makeThumbnail(item, if (single) staged.parts[0] else null, thumbFile)
            val thumb = thumbSize?.let { (w, h) -> TdApi.InputThumbnail(TdApi.InputFileLocal(thumbFile.absolutePath), w, h) }

            val groupId = if (staged.parts.size > 1) {
                row.groupId?.takeIf { row.sha256 == staged.sha256 } ?: randomId()
            } else null
            dao.upsertQueue(row.copy(status = GalleryStatus.UPLOADING, sha256 = staged.sha256, groupId = groupId, sizeBytes = staged.length, updatedAt = System.currentTimeMillis()))

            // 4. Upload every part; the item counts as backed up only when all parts are stored.
            val n = staged.parts.size
            val ids = LongArray(n)
            val alreadyThere = if (groupId != null) dao.getGroupParts(chatId, groupId).filter { it.sha256 == staged.sha256 && it.partCount == n }.associateBy { it.partIndex } else emptyMap()
            var doneBytes = 0L
            var speedAt = System.currentTimeMillis()
            var speedBytes = 0L
            for (i in 0 until n) {
                val part = staged.parts[i]
                alreadyThere[i]?.let {
                    ids[i] = it.messageId
                    doneBytes += part.length()
                    continue
                }
                val tag = GalleryTag(
                    sha256 = staged.sha256,
                    byteLength = staged.length,
                    mimeType = item.mimeType ?: FileUtils.getMimeType(item.displayName),
                    capture = capture,
                    fileModifiedMs = item.dateModifiedSec.takeIf { it > 0L }?.times(1000L),
                    partIndex = i,
                    partCount = n,
                    groupId = groupId,
                    camera = camera,
                    device = device,
                    folder = item.bucketName.takeIf { it.isNotBlank() }
                )
                val base = doneBytes
                val msg = telegram.uploadDocument(
                    slot = slot,
                    chatId = chatId,
                    filePath = part.absolutePath,
                    thumbnail = if (i == 0) thumb else null,
                    caption = GalleryTag.buildCaption(item.displayName, tag),
                    onProgress = { bytes ->
                        val total = base + bytes
                        val frac = if (staged.length > 0) (total.toFloat() / staged.length).coerceIn(0f, 0.99f) else 0f
                        val now2 = System.currentTimeMillis()
                        val speed = if (now2 - speedAt >= 1_000L) {
                            GalleryPolicy.speedBytesPerSec(total - speedBytes, now2 - speedAt).also {
                                speedAt = now2
                                speedBytes = total
                            }
                        } else -1L
                        _state.update { st ->
                            st.copy(currentProgress = frac, currentBytes = total, currentSize = staged.length, speedBps = if (speed >= 0L) speed else st.speedBps)
                        }
                    },
                    shouldAbort = { abortReason(slot) }
                )
                ids[i] = msg.id
                toRemote(chatId, msg, System.currentTimeMillis())?.let { dao.upsertRemote(listOf(it)) }
                doneBytes += part.length()
            }
            dao.upsertQueue(
                row.copy(
                    status = GalleryStatus.DONE,
                    sha256 = staged.sha256,
                    groupId = groupId,
                    sizeBytes = staged.length,
                    remoteChatId = chatId,
                    remoteMessageIds = ids.joinToString(","),
                    uploadedAt = System.currentTimeMillis(),
                    attempts = 0,
                    lastError = null,
                    updatedAt = System.currentTimeMillis()
                )
            )
            _state.update { it.copy(doneThisRun = it.doneThisRun + 1) }
            return GalleryStopReason.NONE
        } catch (e: GalleryTelegram.UploadAborted) {
            // Paused, account switched or Wi-Fi lost: back to the queue without counting a failure.
            withContext(NonCancellable) {
                dao.getQueueItem(row.sourceKey)?.let { dao.upsertQueue(it.copy(status = GalleryStatus.PENDING, updatedAt = System.currentTimeMillis())) }
            }
            return when (e.reason) {
                ABORT_WIFI -> GalleryStopReason.WAITING_FOR_WIFI
                ABORT_MOBILE -> GalleryStopReason.WAITING_FOR_MOBILE
                ABORT_CHARGING -> GalleryStopReason.WAITING_FOR_CHARGING
                ABORT_OFFLINE -> GalleryStopReason.OFFLINE
                ABORT_ACCOUNT -> GalleryStopReason.ACCOUNT_NOT_ACTIVE
                else -> GalleryStopReason.PAUSED
            }
        } catch (e: GalleryTelegram.TelegramError) {
            val current = dao.getQueueItem(row.sourceKey) ?: row
            return fail(dao, current, "telegram:${e.code} ${e.message.orEmpty().take(80)}".trim(), e.retryAfterSec, slot)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                dao.getQueueItem(row.sourceKey)?.let { if (it.status == GalleryStatus.UPLOADING) dao.upsertQueue(it.copy(status = GalleryStatus.PENDING, updatedAt = System.currentTimeMillis())) }
            }
            throw e
        } catch (e: Exception) {
            val current = dao.getQueueItem(row.sourceKey) ?: row
            return fail(dao, current, "error:${e.javaClass.simpleName}" + (e.message?.let { ": " + it.take(60) } ?: ""), null)
        } finally {
            activeUploadSlot = null
            stage.deleteRecursively()
            _state.update { it.copy(currentName = null, currentProgress = 0f, currentBytes = 0L, currentSize = 0L, speedBps = 0L) }
        }
    }


    /** Checked about twice a second during an upload. */
    private fun abortReason(slot: String): String? {
        val settings = settingsStore.read(slot)
        if (!settings.enabled) return ABORT_PAUSED
        if (settingsStore.activeSlot != slot) return ABORT_ACCOUNT
        return when (conditionStop(settings)) {
            null -> null
            GalleryStopReason.WAITING_FOR_WIFI -> ABORT_WIFI
            GalleryStopReason.WAITING_FOR_MOBILE -> ABORT_MOBILE
            GalleryStopReason.WAITING_FOR_CHARGING -> ABORT_CHARGING
            else -> ABORT_OFFLINE
        }
    }

    private suspend fun fail(dao: GalleryDao, row: GalleryQueueEntity, error: String, retryAfterSec: Int?, slot: String? = null): GalleryStopReason {
        if (retryAfterSec != null && retryAfterSec > 0) {
            // Telegram asked to slow down ("retry after N"): not this file's fault, so no failed
            // attempt is counted. A short wait is waited out here and the backup goes on by itself;
            // only a long one ends the pass (a job comes back later).
            val waitMs = (retryAfterSec + 1) * 1000L
            val now = System.currentTimeMillis()
            dao.upsertQueue(row.copy(status = GalleryStatus.PENDING, nextAttemptAt = now + waitMs, lastError = error, updatedAt = now))
            noteError(error)
            if (slot == null || retryAfterSec > MAX_INLINE_FLOOD_WAIT_SEC) return GalleryStopReason.ERROR
            val until = now + waitMs
            while (System.currentTimeMillis() < until) {
                delay(1_000L)
                abortReason(slot)?.let { reason ->
                    return when (reason) {
                        ABORT_WIFI -> GalleryStopReason.WAITING_FOR_WIFI
                        ABORT_MOBILE -> GalleryStopReason.WAITING_FOR_MOBILE
                        ABORT_CHARGING -> GalleryStopReason.WAITING_FOR_CHARGING
                        ABORT_OFFLINE -> GalleryStopReason.OFFLINE
                        ABORT_ACCOUNT -> GalleryStopReason.ACCOUNT_NOT_ACTIVE
                        else -> GalleryStopReason.PAUSED
                    }
                }
            }
            return GalleryStopReason.NONE
        }
        Log.w(TAG, "Item failed: $error")
        _state.update { it.copy(failedThisRun = it.failedThisRun + 1, lastError = error) }
        val attempts = row.attempts + 1
        val wait = maxOf(GalleryPolicy.retryDelayMs(attempts), (retryAfterSec ?: 0) * 1000L)
        dao.upsertQueue(
            row.copy(
                status = GalleryStatus.FAILED,
                attempts = attempts,
                nextAttemptAt = System.currentTimeMillis() + wait,
                lastError = error,
                updatedAt = System.currentTimeMillis()
            )
        )
        // Telegram asked to slow down: stop this pass instead of hitting the next item at once.
        return if (retryAfterSec != null && retryAfterSec > 0) GalleryStopReason.ERROR else GalleryStopReason.NONE
    }

    private class Staged(val parts: List<File>, val length: Long, val sha256: String)

    /**
     * Copies the original into [dir] in parts of at most Telegram's file size limit, named after
     * the original. Returns null when the system refuses the original.
     */
    private fun stageOriginal(item: PhoneMedia, dir: File): Staged? {
        val input = mediaStore.openOriginal(item) ?: return null
        val limit = FileUtils.MAX_FILE_SIZE
        val digest = MessageDigest.getInstance("SHA-256")
        val tmpParts = ArrayList<File>()
        var total = 0L
        input.use { stream ->
            val buffer = ByteArray(256 * 1024)
            var out: FileOutputStream? = null
            var inPart = 0L
            try {
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    var offset = 0
                    while (offset < read) {
                        if (out == null || inPart >= limit) {
                            out?.close()
                            val f = File(dir, "part_${tmpParts.size}")
                            tmpParts += f
                            out = FileOutputStream(f)
                            inPart = 0L
                        }
                        val n = minOf((read - offset).toLong(), limit - inPart).toInt()
                        out!!.write(buffer, offset, n)
                        digest.update(buffer, offset, n)
                        offset += n
                        inPart += n
                        total += n
                    }
                }
                out?.fd?.sync()
            } finally {
                out?.close()
            }
        }
        if (tmpParts.isEmpty()) throw IOException("empty")
        val safe = safeFileName(item.displayName)
        val parts = if (tmpParts.size == 1) {
            listOf(File(dir, safe).also { if (!tmpParts[0].renameTo(it)) throw IOException("rename") })
        } else {
            tmpParts.mapIndexed { i, f ->
                File(dir, "$safe.part${i + 1}of${tmpParts.size}").also { if (!f.renameTo(it)) throw IOException("rename") }
            }
        }
        return Staged(parts, total, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun safeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimStart('.')
        return cleaned.ifEmpty { "media" }.take(200)
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    private fun randomId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    /** Removes temporary copies left by a process that was killed mid-upload. */
    fun cleanStaging() {
        if (activeUploadSlot == null) runCatching { stagingRoot().listFiles()?.forEach { it.deleteRecursively() } }
    }
}
