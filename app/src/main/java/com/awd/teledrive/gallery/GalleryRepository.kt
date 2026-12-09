package com.awd.teledrive.gallery

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.domain.model.ItemMarksLogic
import com.awd.teledrive.gallery.data.GalleryGridRow
import com.awd.teledrive.gallery.data.GalleryLocalRow
import com.awd.teledrive.gallery.data.GalleryStatus
import com.awd.teledrive.gallery.data.GalleryTrashEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Queue counts of the folders currently chosen. */
data class GalleryQueueCounts(
    val pending: Int = 0,
    val uploading: Int = 0,
    val failed: Int = 0,
    val blockedOriginal: Int = 0,
    val done: Int = 0
) {
    val waiting: Int get() = pending + uploading
}

/** One item in the Gallery trash: the cloud backup as shown, and when it was deleted. */
@androidx.compose.runtime.Immutable
data class GalleryTrashItem(val row: GalleryGridRow, val entry: GalleryTrashEntity) {
    val key: String get() = "t_${entry.chatId}_${entry.messageId}"
}

/** What the Gallery screens use. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@Singleton
class GalleryRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val accountDatabaseManager: AccountDatabaseManager,
    private val settingsStore: GallerySettingsStore,
    private val engine: GalleryBackupEngine,
    private val scheduler: GalleryWorkScheduler,
    private val mediaStore: GalleryMediaStore,
    private val telegram: GalleryTelegram,
    private val telegramClient: TelegramClient,
    private val network: GalleryNetwork,
    private val secureSettings: com.awd.teledrive.data.secure.SecureSettings,
    private val cloudState: GalleryCloudState
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val thumbPermits = Semaphore(4)
    private val mediaChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    val settings: StateFlow<GallerySlotSettings> = settingsStore.active
    val engineState: StateFlow<GalleryEngineState> = engine.state

    init {
        // Account switched: put that account's jobs in line with its own settings.
        scope.launch {
            settingsStore.active.map { it.slot }.distinctUntilChanged().collect { slot ->
                runCatching { scheduler.sync(slot) }
            }
        }
        // Photos/videos deleted on the phone (or moved to its trash) leave the Gallery grid within
        // seconds while the app runs, instead of waiting for the daily full scan.
        scope.launch {
            mediaChanges.debounce(2_500L).collect {
                runCatching { engine.checkPhonePresence(settingsStore.activeSlot) }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                android.net.Uri.parse("content://media"),
                true,
                object : android.database.ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        mediaChanges.tryEmit(Unit)
                    }
                }
            )
        }
    }

    /**
     * Completed Gallery items of the open account, from every place they were backed up to (Saved
     * Messages and the Gallery channel). The same file stored in both places is shown once.
     */
    val gridRows: Flow<List<GalleryGridRow>> = settingsStore.active
        .map { it.slot }
        .distinctUntilChanged()
        .flatMapLatest { slot ->
            // Items in the trash on another phone (or before a reinstall) are hidden at once, also
            // before this phone's trash list was brought in line.
            val trashedKeys = cloudState.marksFlow(slot)
                .map { marks -> marks.filterValues { ItemMarksLogic.isTrashed(it) }.keys }
                .distinctUntilChanged()
            combine(accountDatabaseManager.getGalleryDatabase(slot).galleryDao().galleryGridFlow(), trashedKeys) { rows, trashed ->
                val seen = HashSet<String>(rows.size)
                rows.filter { row ->
                    val sha = row.sha256
                    (sha == null || ItemMarksLogic.galleryKey(sha, row.byteLength) !in trashed) &&
                        seen.add(sha?.let { "s:$it:${row.byteLength}" } ?: "m:${row.chatId}:${row.messageId}")
                }
            }
        }

    /** Favourite Gallery items of the open account ("<sha256>:<length>"), the same on every phone. */
    val favoriteKeys: Flow<Set<String>> = settingsStore.active
        .map { it.slot }
        .distinctUntilChanged()
        .flatMapLatest { slot ->
            cloudState.marksFlow(slot).map { marks -> marks.filterValues { ItemMarksLogic.isStarred(it) }.keys }
        }
        .distinctUntilChanged()

    val queueCounts: Flow<GalleryQueueCounts> = settingsStore.active
        .map { Triple(it.slot, it.mode, it.selectedBuckets) }
        .distinctUntilChanged()
        .flatMapLatest { (slot, mode, buckets) ->
            val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
            val source = if (mode == GalleryPolicy.FolderMode.ALL) dao.statusCountsAllFlow()
            else if (buckets.isEmpty()) flowOf(emptyList())
            else dao.statusCountsSelectedFlow(buckets.toList())
            source.map { list ->
                val m = list.associate { it.status to it.count }
                GalleryQueueCounts(
                    pending = (m[GalleryStatus.PENDING] ?: 0),
                    uploading = (m[GalleryStatus.UPLOADING] ?: 0),
                    failed = (m[GalleryStatus.FAILED] ?: 0),
                    blockedOriginal = (m[GalleryStatus.BLOCKED_ORIGINAL] ?: 0),
                    done = (m[GalleryStatus.DONE] ?: 0)
                )
            }
        }

    val lastError: Flow<String?> = settingsStore.active.map { it.slot }.distinctUntilChanged().flatMapLatest { slot ->
        accountDatabaseManager.getGalleryDatabase(slot).galleryDao().lastErrorFlow()
    }

    /** Phone photos/videos of the chosen folders that are not in the cloud yet. */
    val localRows: Flow<List<GalleryLocalRow>> = settingsStore.active
        .map { Triple(it.slot, it.mode, it.selectedBuckets) }
        .distinctUntilChanged()
        .flatMapLatest { (slot, mode, buckets) ->
            val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
            when {
                mode == GalleryPolicy.FolderMode.ALL -> dao.localNotBackedUpAllFlow()
                buckets.isEmpty() -> flowOf(emptyList())
                else -> dao.localNotBackedUpSelectedFlow(buckets.toList())
            }
        }

    /** When the last file of the open account was backed up (0 = never). */
    val lastBackupAt: Flow<Long> = settingsStore.active.map { it.slot }.distinctUntilChanged().flatMapLatest { slot ->
        accountDatabaseManager.getGalleryDatabase(slot).galleryDao().lastBackupAtFlow().map { it ?: 0L }
    }

    /** The old shared "Backup over Wi-Fi only" setting (used until Gallery's own network choice is made). */
    fun wifiOnly(): Boolean = secureSettings.legacySharedWifiOnly()

    fun networkMode(): GalleryPolicy.NetworkMode = settingsStore.active.value.effectiveNetworkMode(wifiOnly())

    fun networkDecision(): GalleryPolicy.NetworkDecision = network.decide(networkMode())

    fun isCharging(): Boolean = network.isCharging()

    fun lastRun(): GalleryLastRun = engine.lastRun(settingsStore.activeSlot)

    /** Bytes still to upload in the chosen folders (for the time estimate). */
    suspend fun remainingBytes(): Long = withContext(Dispatchers.IO) {
        val s = settingsStore.active.value
        val dao = accountDatabaseManager.getGalleryDatabase(s.slot).galleryDao()
        runCatching {
            when {
                s.mode == GalleryPolicy.FolderMode.ALL -> dao.remainingBytesAll()
                s.selectedBuckets.isEmpty() -> 0L
                else -> dao.remainingBytesSelected(s.selectedBuckets.toList())
            }
        }.getOrDefault(0L)
    }

    /** Content URI of a phone photo/video (for sharp previews and opening it). */
    fun phoneUri(volume: String, mediaId: Long, isVideo: Boolean): android.net.Uri = mediaStore.contentUri(volume, mediaId, isVideo)

    /** True only if [uri] still points at a file on this phone that we can read (checked now). */
    suspend fun phoneCopyExists(uri: android.net.Uri?): Boolean = uri != null && withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns._ID), null, null, null)
                ?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    fun mediaAccess(): MediaAccess = mediaStore.mediaAccess()
    fun hasOriginalAccess(): Boolean = mediaStore.hasOriginalAccess()
    fun permissionsToRequest(): Array<String> = mediaStore.permissionsToRequest()

    suspend fun listFolders(): List<PhoneFolder> = withContext(Dispatchers.IO) {
        if (mediaStore.mediaAccess() == MediaAccess.NONE) emptyList() else mediaStore.listFolders()
    }

    fun defaultCameraBuckets(folders: List<PhoneFolder>): Set<String> = mediaStore.defaultCameraBuckets(folders)

    // ---- settings changes ---------------------------------------------------------------------

    /** Finishes setup for the open account (also used to change folders later). */
    fun saveSetup(enabled: Boolean, mode: GalleryPolicy.FolderMode, buckets: Set<String>) {
        val slot = settingsStore.activeSlot
        settingsStore.update(slot) { it.copy(setupDone = true, firstVisitHandled = true, enabled = enabled, mode = mode, selectedBuckets = buckets) }
        pinNetworkMode(slot)
        scheduler.sync(slot)
        if (enabled) startNow(slot, rescan = true)
    }

    /** Pauses or resumes backup. Never deletes anything on the phone or in the cloud. */
    fun setEnabled(enabled: Boolean) {
        val slot = settingsStore.activeSlot
        settingsStore.update(slot) { it.copy(setupDone = true, enabled = enabled) }
        scheduler.sync(slot)
        if (enabled) startNow(slot, rescan = false)
    }

    /** Gallery's own network choice (independent of Folder Sync). */
    fun setNetworkMode(mode: GalleryPolicy.NetworkMode) = changeSetting { it.copy(networkMode = mode) }

    fun setChargingOnly(only: Boolean) = changeSetting { it.copy(chargingOnly = only) }

    /** Where new uploads go. Items already backed up stay where they are. */
    fun setLocation(location: GalleryLocation) = changeSetting { it.copy(location = location) }

    fun setMediaTypes(types: GalleryPolicy.MediaTypes) = changeSetting { it.copy(mediaTypes = types) }

    /** On: only photos/videos added from now on. Off: also everything already on the phone. */
    fun setOnlyNew(only: Boolean) = changeSetting {
        it.copy(onlyNewSinceSec = if (only) (it.onlyNewSinceSec.takeIf { v -> v > 0L } ?: (System.currentTimeMillis() / 1000L)) else 0L)
    }

    private fun changeSetting(change: (GallerySlotSettings) -> GallerySlotSettings) {
        val slot = settingsStore.activeSlot
        val updated = settingsStore.update(slot, change)
        scheduler.sync(slot)
        scope.launch {
            runCatching { engine.applyFilters(slot) }
            if (updated.setupDone && updated.enabled) startNow(slot, rescan = false)
        }
    }

    /**
     * Starts uploading now: in this process right away (the app is open), plus an expedited job
     * that keeps going in the background. Only one pass per account ever runs at a time.
     */
    private fun startNow(slot: String, rescan: Boolean) {
        scheduler.runNow(slot)
        scope.launch {
            if (rescan) runCatching { engine.scan(slot, force = false) }
            if (!engine.isRunning(slot)) runCatching { engine.run(slot) }
            else engine.requestRerunIfRunning(slot)
        }
    }

    fun markFirstVisitHandled() {
        val slot = settingsStore.activeSlot
        if (!settingsStore.read(slot).firstVisitHandled) settingsStore.update(slot) { it.copy(firstVisitHandled = true) }
    }

    /** Re-checks jobs after the shared "Wi-Fi only" setting changed. */
    fun onNetworkPreferenceChanged() {
        val slot = settingsStore.activeSlot
        scheduler.sync(slot)
    }

    fun retryFailed() {
        val slot = settingsStore.activeSlot
        scope.launch {
            accountDatabaseManager.getGalleryDatabase(slot).galleryDao().resetFailed(System.currentTimeMillis())
            startNow(slot, rescan = false)
        }
    }

    /**
     * Gallery used to follow the shared "Backup over Wi-Fi only" setting. Copy that value once into
     * Gallery's own network choice, so later changes to the Folder Sync setting do not affect it.
     */
    private fun pinNetworkMode(slot: String) {
        val s = settingsStore.read(slot)
        if (s.networkMode == null) {
            val mode = s.effectiveNetworkMode(wifiOnly())
            settingsStore.update(slot) { it.copy(networkMode = mode) }
        }
    }

    /** "Back up now": starts at once; a pass that is already running goes round once more. */
    fun backUpNow() {
        val slot = settingsStore.activeSlot
        val s = settingsStore.read(slot)
        if (!s.setupDone || !s.enabled) return
        if (engine.requestRerunIfRunning(slot)) return
        // Replace a job that may be stuck waiting under an old network rule.
        scheduler.runNowReplacing(slot)
        scope.launch { runCatching { engine.run(slot) } }
    }

    /** App start / account switch: restore jobs, clear leftovers of a killed process, continue uploads. */
    fun onAppStart() {
        scope.launch {
            engine.cleanStaging()
            runCatching { forgetWrongPreviewsOnce() }
            val slot = settingsStore.activeSlot
            if (settingsStore.read(slot).setupDone) pinNetworkMode(slot)
            scheduler.sync(slot)
            val s = settingsStore.read(slot)
            if (s.setupDone && s.enabled) {
                // Let the app finish starting (and Telegram connect) first.
                kotlinx.coroutines.delay(5_000L)
                if (!engine.isRunning(slot)) runCatching { engine.run(slot) }
            }
        }
    }

    /**
     * 3.9.9: older versions reused Telegram file ids from an earlier app run, so some Gallery tiles
     * showed another file's picture (e.g. an old Saved Messages photo). Once per account the stored
     * paths are forgotten, and once per install the sharp previews and Coil's caches are emptied;
     * correct previews are made again as tiles are shown.
     */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private suspend fun forgetWrongPreviewsOnce() {
        val prefs = context.getSharedPreferences("gallery_fixes", Context.MODE_PRIVATE)
        val slot = settingsStore.activeSlot
        val slotKey = "paths_399_$slot"
        if (!prefs.getBoolean(slotKey, false)) {
            accountDatabaseManager.getGalleryDatabase(slot).galleryDao().forgetAllPaths()
            prefs.edit().putBoolean(slotKey, true).apply()
        }
        if (!prefs.getBoolean("previews_399", false)) {
            File(context.cacheDir, "sharp_previews").listFiles()?.forEach { it.deleteRecursively() }
            val loader = coil.Coil.imageLoader(context)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
            prefs.edit().putBoolean("previews_399", true).apply()
        }
    }

    // ---- refresh when the Gallery is opened ------------------------------------------------------

    @Volatile private var lastOpenRefresh = 0L

    /**
     * Light refresh when the Gallery tab is shown: new cloud items and new phone media. Rate limited
     * and incremental, so opening the tab never rescans or rehashes the whole library.
     */
    fun refreshOnOpen(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastOpenRefresh < 60_000L) return
        lastOpenRefresh = now
        val slot = settingsStore.activeSlot
        scope.launch {
            val s = settingsStore.read(slot)
            if (!s.setupDone) return@launch
            // New phone photos show up at once (also offline).
            if (s.enabled && mediaStore.mediaAccess() != MediaAccess.NONE) runCatching { engine.scan(slot, force = false) }
            // Files deleted on the phone (or in its trash) leave the grid; their backups stay.
            runCatching { engine.checkPhonePresence(slot) }
            if (telegram.isAuthorized(slot)) {
                // Trash, restores and favourites made on other phones (or before a reinstall).
                runCatching { cloudState.load(slot) }
                runCatching { engine.applyCloudMarks(slot) }
                // Items 30 days in the Gallery trash are deleted from the cloud.
                runCatching { engine.purgeTrash(slot, expiredOnly = true) }
            }
            if ((force || !s.enabled) && telegram.isAuthorized(slot)) {
                // Safe next to a running pass: unfinished sends are left alone here.
                runCatching { engine.refreshAllLocations(slot, force = force, cleanupStalePending = false) }
            }
            // Uploads start (or continue) without waiting for a background job; the pass also reads new cloud items.
            if (s.enabled) startNow(slot, rescan = false)
        }
    }

    // ---- thumbnails and files -------------------------------------------------------------------

    // ---- fresh Telegram file ids ------------------------------------------------------------------

    /** The file and preview of one backup message, as known in this app run. */
    private data class FreshIds(val fileId: Int, val thumbId: Int?)

    /**
     * TDLib file ids are only valid while the app runs (after a restart the same number can mean
     * another file, e.g. an old Saved Messages photo). Ids are read from the message once per run,
     * stored with the row, and only then used.
     */
    private val freshIds = java.util.concurrent.ConcurrentHashMap<String, FreshIds>()

    private suspend fun freshIds(slot: String, chatId: Long, messageId: Long): FreshIds? {
        val key = "$slot:$chatId:$messageId"
        freshIds[key]?.let { return it }
        val doc = (telegram.getMessage(slot, chatId, messageId)?.content as? org.drinkless.tdlib.TdApi.MessageDocument)?.document
            ?: return null
        val file = doc.document
        val thumb = doc.thumbnail?.file
        val ids = FreshIds(file.id, thumb?.id?.takeIf { it != 0 })
        runCatching {
            accountDatabaseManager.getGalleryDatabase(slot).galleryDao().updateFileIds(
                chatId, messageId, ids.fileId, ids.thumbId,
                thumb?.local?.path?.takeIf { thumb.local.isDownloadingCompleted && it.isNotEmpty() && File(it).exists() },
                file.local.path.takeIf { file.local.isDownloadingCompleted && it.isNotEmpty() && File(it).exists() }
            )
        }
        freshIds[key] = ids
        return ids
    }

    /** This run's id of the backup's file (for sharp previews), or null when the message is gone. */
    suspend fun currentFileId(row: GalleryGridRow): Int? = withContext(Dispatchers.IO) {
        thumbPermits.withPermit { freshIds(settingsStore.activeSlot, row.chatId, row.messageId) }?.fileId
    }

    // ---- thumbnails and files -------------------------------------------------------------------

    /** Local path of the item's small preview, downloading it if needed (limited concurrency). */
    suspend fun thumbnailPath(row: GalleryGridRow): String? = withContext(Dispatchers.IO) {
        val slot = settingsStore.activeSlot
        thumbPermits.withPermit {
            val ids = freshIds(slot, row.chatId, row.messageId) ?: return@withPermit null
            val thumbId = ids.thumbId ?: return@withPermit null
            val path = telegram.downloadFile(slot, thumbId, 8, 60_000L) ?: return@withPermit null
            runCatching { accountDatabaseManager.getGalleryDatabase(slot).galleryDao().updateThumbnailPath(row.chatId, row.messageId, path) }
            path
        }
    }

    /** Viewer: the full file's path when TDLib already has it, else null. [fileId] must be from this run. */
    private suspend fun existingLocalPath(slot: String, row: GalleryGridRow, fileId: Int): String? {
        if (fileId == 0) return null
        val f = telegram.send(slot, org.drinkless.tdlib.TdApi.GetFile(fileId)) as? org.drinkless.tdlib.TdApi.File
            ?: return null
        val path = f.local.path.takeIf { f.local.isDownloadingCompleted && it.isNotEmpty() && File(it).exists() }
            ?: return null
        runCatching { accountDatabaseManager.getGalleryDatabase(slot).galleryDao().updateLocalPath(row.chatId, row.messageId, path) }
        return path
    }

    /**
     * Viewer: downloads a cloud-only backup (one part) and returns its path. Progress 0..1 goes to
     * [onProgress]. Cancelling the caller (the page was swiped away) stops the transfer; TDLib keeps
     * what arrived, so coming back continues where it stopped.
     */
    suspend fun downloadForViewer(row: GalleryGridRow, onProgress: (Float) -> Unit): String? = withContext(Dispatchers.IO) {
        val slot = settingsStore.activeSlot
        // The message gives this run's file id (a stored id may mean another file after a restart).
        val fileId = freshIds(slot, row.chatId, row.messageId)?.fileId?.takeIf { it != 0 } ?: return@withContext null
        existingLocalPath(slot, row, fileId)?.let { return@withContext it }
        com.awd.teledrive.data.repository.UserRequestedFiles.add(fileId)
        telegram.send(slot, org.drinkless.tdlib.TdApi.DownloadFile(fileId, 32, 0, 0, false))
        var done = false
        try {
            var idleRounds = 0
            while (true) {
                val f = telegram.send(slot, org.drinkless.tdlib.TdApi.GetFile(fileId)) as? org.drinkless.tdlib.TdApi.File
                if (f != null) {
                    val path = f.local.path
                    if (f.local.isDownloadingCompleted && path.isNotEmpty() && File(path).exists()) {
                        done = true
                        runCatching { accountDatabaseManager.getGalleryDatabase(slot).galleryDao().updateLocalPath(row.chatId, row.messageId, path) }
                        onProgress(1f)
                        return@withContext path
                    }
                    val total = if (f.size > 0) f.size else f.expectedSize
                    if (total > 0) onProgress((f.local.downloadedSize.toFloat() / total).coerceIn(0f, 1f))
                    // Not downloading any more (network gone, file gone): ask again, then give up.
                    if (!f.local.isDownloadingActive) {
                        if (++idleRounds > 6) return@withContext null
                        telegram.send(slot, org.drinkless.tdlib.TdApi.DownloadFile(fileId, 32, 0, 0, false))
                    } else idleRounds = 0
                }
                kotlinx.coroutines.delay(400)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } finally {
            if (!done) {
                telegramClient.sendToSlot(slot, org.drinkless.tdlib.TdApi.CancelDownloadFile(fileId, false)) { }
            }
        }
    }

    // ---- Gallery trash and "Backup stopped" -----------------------------------------------------

    /** Items in the Gallery trash of the open account, newest first, with the time they were deleted. */
    val trashItems: Flow<List<GalleryTrashItem>> = settingsStore.active
        .map { it.slot }
        .distinctUntilChanged()
        .flatMapLatest { slot ->
            val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
            combine(dao.trashedGridFlow(), dao.trashFlow()) { rows, trash ->
                val bySha = HashMap<String, GalleryTrashEntity>()
                val byMessage = HashMap<Pair<Long, Long>, GalleryTrashEntity>()
                trash.forEach { t ->
                    t.sha256?.let { sha -> bySha.putIfAbsent("$sha:${t.byteLength}", t) }
                    byMessage[t.chatId to t.messageId] = t
                }
                val seen = HashSet<String>(rows.size)
                rows.mapNotNull { row ->
                    val t = byMessage[row.chatId to row.messageId]
                        ?: row.sha256?.let { bySha["$it:${row.byteLength}"] }
                        ?: return@mapNotNull null
                    // One tile per trashed item, even when it has copies in several places.
                    if (!seen.add("${t.chatId}:${t.messageId}")) return@mapNotNull null
                    GalleryTrashItem(row, t)
                }.sortedByDescending { it.entry.trashedAt }
            }
        }

    /** Phone photos/videos the user deleted in TeleNest or stopped backing up ("Backup stopped" list). */
    val removedRows: Flow<List<GalleryLocalRow>> = settingsStore.active
        .map { it.slot }
        .distinctUntilChanged()
        .flatMapLatest { slot -> accountDatabaseManager.getGalleryDatabase(slot).galleryDao().removedOnPhoneFlow() }

    /**
     * Deletes Gallery items in TeleNest: they go to the Gallery trash and are hidden at once. Their
     * cloud backups are deleted after 30 days (or when the trash is emptied). Phone files are never
     * touched. Returns how many items were moved.
     */
    suspend fun moveToTrash(rows: List<GalleryGridRow>): Int = withContext(Dispatchers.IO) {
        if (rows.isEmpty()) return@withContext 0
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val now = System.currentTimeMillis()
        dao.upsertTrash(rows.map { r ->
            GalleryTrashEntity(r.chatId, r.messageId, r.sha256, r.byteLength, r.displayName, r.isVideo, now)
        })
        // Kept in the cloud: the item stays in the trash after a reinstall and on every phone.
        val keys = rows.mapNotNull { r -> r.sha256?.let { ItemMarksLogic.galleryKey(it, r.byteLength) } }
        if (keys.isNotEmpty()) cloudState.change(slot) { marks -> keys.forEach { k -> marks[k] = ItemMarksLogic.trashed(marks[k], now) } }
        rows.size
    }

    /** Takes items out of the trash: shown in the Gallery again and kept in the cloud. */
    suspend fun restoreFromTrash(items: List<GalleryTrashItem>): Int = withContext(Dispatchers.IO) {
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val now = System.currentTimeMillis()
        for (item in items) {
            val t = item.entry
            dao.deleteTrash(t.chatId, t.messageId)
            // A delete that failed half way already marked the phone copies "removed": undo that.
            t.sha256?.let { dao.unremoveBySha(it, now) }
        }
        val keys = items.mapNotNull { i -> i.entry.sha256?.let { ItemMarksLogic.galleryKey(it, i.entry.byteLength) } }
        if (keys.isNotEmpty()) cloudState.change(slot) { marks -> keys.forEach { k -> marks[k] = ItemMarksLogic.restored(marks[k], now) } }
        if (items.isNotEmpty()) kickAfterChange()
        items.size
    }

    /** Deletes these trashed items from the cloud now. Returns how many were deleted. */
    suspend fun deleteFromTrashNow(items: List<GalleryTrashItem>): Int =
        engine.purgeTrash(settingsStore.activeSlot, expiredOnly = false, only = items.map { it.entry })

    /** Extra copies of the same files in the cloud (null when the cloud could not be read completely). */
    suspend fun findDuplicates(): GalleryBackupEngine.DuplicatePlan? = engine.findDuplicates(settingsStore.activeSlot)

    /** Deletes the extra copies; null while a backup is running. */
    suspend fun removeDuplicates(plan: GalleryBackupEngine.DuplicatePlan): Int? = engine.removeDuplicates(settingsStore.activeSlot, plan)

    /** Empties the trash: every item in it is deleted from the cloud now. */
    suspend fun emptyTrash(): Int = engine.purgeTrash(settingsStore.activeSlot, expiredOnly = false)

    /**
     * "Back up again" for items in the "Backup stopped" list: the phone files are queued again
     * (also other phone copies with the same bytes).
     */
    suspend fun backUpAgain(rows: List<GalleryLocalRow>): Int = withContext(Dispatchers.IO) {
        if (rows.isEmpty()) return@withContext 0
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val now = System.currentTimeMillis()
        val keys = rows.map { it.sourceKey }
        val items = keys.chunked(500).flatMap { dao.getQueueItems(it) }
        items.mapNotNull { it.sha256 }.distinct().forEach { dao.unremoveBySha(it, now) }
        keys.chunked(500).forEach { dao.unremoveByKeys(it, now) }
        // Allowed again on every phone (and after a reinstall).
        val shas = items.mapNotNull { it.sha256?.lowercase() }.toHashSet()
        if (shas.isNotEmpty()) cloudState.change(slot) { m ->
            m.keys.filter { it.substringBeforeLast(':') in shas }.forEach { k -> m[k] = ItemMarksLogic.restored(m[k], now) }
        }
        kickAfterChange()
        rows.size
    }

    /**
     * "Don't back up" for phone items that are not in the cloud yet: hidden from the Gallery and
     * listed under "Backup stopped". The phone files are not touched. Items being sent right now
     * are left as they are.
     */
    suspend fun stopBackingUp(rows: List<GalleryLocalRow>): Int = withContext(Dispatchers.IO) {
        if (rows.isEmpty()) return@withContext 0
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val now = System.currentTimeMillis()
        val changed = rows.map { it.sourceKey }.chunked(500).sumOf { dao.markRemovedByKeys(it, now) }
        // Kept in the cloud too, so a reinstall (or another phone) does not back them up after all.
        // The bytes are read in the background; files that are in the cloud already are left alone.
        scope.launch {
            for (r in rows) {
                val q = dao.getQueueItems(listOf(r.sourceKey)).firstOrNull() ?: continue
                if (q.status != GalleryStatus.REMOVED) continue
                val (sha, length) = q.sha256?.let { it to q.sizeBytes }
                    ?: engine.hashPhoneItem(q.volumeName, q.mediaId, q.isVideo)?.also { (h, _) -> dao.setShaIfMissing(q.sourceKey, h) }
                    ?: continue
                if (dao.findRemoteBySha(sha).any { it.byteLength == length }) continue
                val key = ItemMarksLogic.galleryKey(sha, length)
                cloudState.change(slot) { m -> m[key] = ItemMarksLogic.purged(m[key], now) }
            }
        }
        changed
    }

    /**
     * Stars or unstars Gallery items. Kept in the cloud by their bytes (SHA-256), so a favourite
     * stays one after a reinstall and on every phone. Phone items whose bytes were never read are
     * read now. Returns how many items were changed.
     */
    suspend fun setFavorite(cloud: List<GalleryGridRow>, local: List<GalleryLocalRow>, favorite: Boolean): Int = withContext(Dispatchers.IO) {
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val keys = LinkedHashSet<String>()
        cloud.forEach { r -> r.sha256?.let { keys += ItemMarksLogic.galleryKey(it, r.byteLength) } }
        for (r in local) {
            val known = r.sha256
            if (known != null) {
                keys += ItemMarksLogic.galleryKey(known, r.sizeBytes)
                continue
            }
            val (sha, length) = engine.hashPhoneItem(r.volumeName, r.mediaId, r.isVideo) ?: continue
            dao.setShaIfMissing(r.sourceKey, sha)
            keys += ItemMarksLogic.galleryKey(sha, length)
        }
        if (keys.isEmpty()) return@withContext 0
        val now = System.currentTimeMillis()
        val shas = keys.mapTo(HashSet()) { it.substringBeforeLast(':') }
        cloudState.change(slot) { m ->
            if (favorite) {
                keys.forEach { k -> m[k] = ItemMarksLogic.starred(m[k], true, now) }
            } else {
                // Every entry of these bytes (a size reported differently by another phone too).
                (m.keys.filter { it.substringBeforeLast(':') in shas } + keys).toSet()
                    .forEach { k -> m[k] = ItemMarksLogic.starred(m[k], false, now) }
            }
        }
        keys.size
    }

    private fun kickAfterChange() {
        val slot = settingsStore.activeSlot
        val s = settingsStore.read(slot)
        if (s.setupDone && s.enabled) startNow(slot, rescan = false)
    }

    /**
     * Copies a phone photo/video to a private staging file, so Drive can upload it. Old staged
     * files (older than a day) are cleaned up first. Throws [com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException]
     * when the phone has too little free space.
     */
    suspend fun stagePhoneFile(uri: android.net.Uri, name: String, expectedBytes: Long = 0L): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "gallery_to_drive").apply { mkdirs() }
        val dayAgo = System.currentTimeMillis() - 24 * 3_600_000L
        dir.listFiles()?.forEach { if (it.lastModified() < dayAgo) it.deleteRecursively() }
        val requiredBytes = expectedBytes.takeIf { it > 0L } ?: runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
            } ?: 0L
        }.getOrDefault(0L)
        if (requiredBytes > 0L) {
            com.awd.teledrive.core.utils.FileUtils.requireSpace(requiredBytes, dir)
        }
        val targetDir = File(dir, System.nanoTime().toString()).apply { mkdirs() }
        val target = File(targetDir, name.replace('/', '_'))
        try {
            // The exact original (with its location data) when the app may read it, like the backup.
            val source = if (Build.VERSION.SDK_INT >= 29 && mediaStore.hasOriginalAccess()) {
                runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
            } else uri
            val input = runCatching { context.contentResolver.openInputStream(source) }.getOrNull()
                ?: context.contentResolver.openInputStream(uri)
                ?: run {
                    targetDir.deleteRecursively()
                    return@withContext null
                }
            input.use { ins -> target.outputStream().use { ins.copyTo(it, 256 * 1024) } }
            target
        } catch (e: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException) {
            targetDir.deleteRecursively()
            throw e
        } catch (e: java.io.IOException) {
            targetDir.deleteRecursively()
            if (e.message?.contains("ENOSPC", ignoreCase = true) == true ||
                e.message?.contains("No space", ignoreCase = true) == true
            ) {
                throw com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException(
                    needed = requiredBytes + com.awd.teledrive.core.utils.FileUtils.SPACE_RESERVE,
                    free = com.awd.teledrive.core.utils.FileUtils.freeBytes(dir)
                )
            }
            null
        } catch (_: Exception) {
            targetDir.deleteRecursively()
            null
        }
    }

    sealed class RestoreResult {
        data class Saved(val displayPath: String) : RestoreResult()
        data object Mismatch : RestoreResult()
        data object Failed : RestoreResult()
    }

    /**
     * Downloads every part of a split backup in order, joins them and saves the file to
     * Download/TeleNest. Kept only when its SHA-256 matches the original's; otherwise removed.
     */
    suspend fun restoreToPhone(row: GalleryGridRow, onProgress: (Float) -> Unit): RestoreResult = withContext(Dispatchers.IO) {
        val slot = settingsStore.activeSlot
        val dao = accountDatabaseManager.getGalleryDatabase(slot).galleryDao()
        val parts = if (row.partCount > 1 && row.groupId != null) dao.getGroupParts(row.chatId, row.groupId) else listOfNotNull(dao.getRemote(row.chatId, row.messageId))
        if (parts.size != row.partCount || parts.map { it.partIndex } != (0 until row.partCount).toList()) return@withContext RestoreResult.Failed
        val paths = ArrayList<String>()
        for ((i, p) in parts.withIndex()) {
            val fileId = freshIds(slot, p.chatId, p.messageId)?.fileId ?: return@withContext RestoreResult.Failed
            val path = telegram.downloadFile(slot, fileId, 16, 6 * 3_600_000L) ?: return@withContext RestoreResult.Failed
            paths += path
            onProgress((i + 1).toFloat() / (parts.size + 1))
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val capture = CaptureTime(row.captureLocalMs, row.captureOffsetMin, row.captureInstantMs, CaptureSource.fromCode(row.captureSource))
        val dateMs = CaptureTimeParser.restoreInstantMs(capture, row.fileModifiedMs, java.util.TimeZone.getDefault())
        val target = createDownloadTarget(row.displayName, row.mimeType, dateMs) ?: return@withContext RestoreResult.Failed
        var total = 0L
        val ok = try {
            target.open().use { out ->
                val buffer = ByteArray(256 * 1024)
                for (path in paths) {
                    File(path).inputStream().use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            total += n
                        }
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            (row.sha256 == null || sha == row.sha256) && (row.byteLength <= 0 || total == row.byteLength)
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            target.discard()
            return@withContext if (total > 0) RestoreResult.Mismatch else RestoreResult.Failed
        }
        target.publish()
        onProgress(1f)
        RestoreResult.Saved("Download/TeleEndless/${row.displayName}")
    }

    private interface DownloadTarget {
        fun open(): OutputStream
        fun publish()
        fun discard()
    }

    /** [dateMs]: the original date, so the phone's gallery shows the file on its own day, not today. */
    private fun createDownloadTarget(name: String, mime: String, dateMs: Long?): DownloadTarget? {
        return if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            fun values(withDate: Boolean) = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TeleEndless")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (withDate && dateMs != null) put(MediaStore.MediaColumns.DATE_TAKEN, dateMs)
            }
            val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values(true)) }.getOrNull()
                ?: runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values(false)) }.getOrNull()
                ?: return null
            object : DownloadTarget {
                override fun open(): OutputStream = resolver.openOutputStream(uri, "w") ?: throw java.io.IOException("open")
                override fun publish() {
                    resolver.update(uri, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                        // The media scan that runs when the file is published may reset it: set it again.
                        if (dateMs != null) put(MediaStore.MediaColumns.DATE_TAKEN, dateMs)
                    }, null, null)
                }
                override fun discard() {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TeleEndless").apply { mkdirs() }
            var file = File(dir, name)
            var i = 1
            while (file.exists()) file = File(dir, "${name.substringBeforeLast('.')} ($i).${name.substringAfterLast('.', "")}".trimEnd('.')).also { i++ }
            val tmp = File(dir, ".${file.name}.part")
            object : DownloadTarget {
                override fun open(): OutputStream = tmp.outputStream()
                override fun publish() {
                    tmp.renameTo(file)
                    if (dateMs != null) runCatching { file.setLastModified(dateMs) }
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
                }
                override fun discard() {
                    tmp.delete()
                }
            }
        }
    }
}
