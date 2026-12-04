package com.awd.teledrive.gallery

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.di.AccountDatabaseManager
import com.awd.teledrive.gallery.data.GalleryGridRow
import com.awd.teledrive.gallery.data.GalleryStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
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

/** What the Gallery screens use. */
@OptIn(ExperimentalCoroutinesApi::class)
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
    private val autosyncManager: dagger.Lazy<com.awd.teledrive.data.repository.AutosyncManager>
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val thumbPermits = Semaphore(4)

    val settings: StateFlow<GallerySlotSettings> = settingsStore.active
    val engineState: StateFlow<GalleryEngineState> = engine.state

    init {
        // Account switched: put that account's jobs in line with its own settings.
        scope.launch {
            settingsStore.active.map { it.slot }.distinctUntilChanged().collect { slot ->
                runCatching { scheduler.sync(slot) }
            }
        }
        // Downloads finished anywhere in the app (viewer, thumbnails) are remembered for the Gallery.
        scope.launch {
            telegramClient.fileUpdates.collect { update ->
                val f = update.file
                if (f.local.isDownloadingCompleted && f.local.path.isNotEmpty()) {
                    runCatching {
                        val dao = accountDatabaseManager.getGalleryDatabase(settingsStore.activeSlot).galleryDao()
                        dao.updateLocalPath(f.id, f.local.path)
                        dao.updateThumbnailPath(f.id, f.local.path)
                    }
                }
            }
        }
    }

    /** Completed Gallery items of the open account (empty until its channel is known). */
    val gridRows: Flow<List<GalleryGridRow>> = settingsStore.active
        .map { it.slot to it.galleryChatId }
        .distinctUntilChanged()
        .flatMapLatest { (slot, chatId) ->
            if (chatId == 0L) flowOf(emptyList())
            else accountDatabaseManager.getGalleryDatabase(slot).galleryDao().galleryGridFlow(chatId)
        }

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

    /** The "Backup over Wi-Fi only" setting, shared with Folder Sync. */
    fun wifiOnly(): Boolean = autosyncManager.get().globalSettings.value.wifiOnly

    fun networkDecision(): GalleryPolicy.NetworkDecision = network.decide(wifiOnly())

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
        scheduler.sync(slot)
        if (enabled) scheduler.runNow(slot)
    }

    /** Pauses or resumes backup. Never deletes anything on the phone or in the cloud. */
    fun setEnabled(enabled: Boolean) {
        val slot = settingsStore.activeSlot
        settingsStore.update(slot) { it.copy(setupDone = true, enabled = enabled) }
        scheduler.sync(slot)
        if (enabled) scheduler.runNow(slot)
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
            scheduler.runNow(slot)
        }
    }

    fun backUpNow() {
        val slot = settingsStore.activeSlot
        if (!engine.requestRerunIfRunning(slot)) scheduler.runNow(slot)
    }

    /** App start / account switch: restore jobs and clear leftovers of a killed process. */
    fun onAppStart() {
        scope.launch {
            engine.cleanStaging()
            scheduler.sync(settingsStore.activeSlot)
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
            if (!telegram.isAuthorized(slot)) return@launch
            val chatId = if (s.galleryChatId != 0L) s.galleryChatId else engine.ensureChannel(slot, create = false) ?: 0L
            if (chatId != 0L && !engine.isRunning(slot)) {
                runCatching { engine.refreshIndex(slot, chatId, force = force, cleanupStalePending = false) }
            }
            if (s.enabled && !engine.isRunning(slot)) {
                runCatching { engine.scan(slot, force = false) }
                // New items found while the app is open: start uploading without waiting for a job.
                scheduler.runNow(slot)
            }
        }
    }

    // ---- thumbnails and files -------------------------------------------------------------------

    /** Local path of the item's small preview, downloading it if needed (limited concurrency). */
    suspend fun thumbnailPath(row: GalleryGridRow): String? = withContext(Dispatchers.IO) {
        row.thumbnailPath?.takeIf { File(it).exists() }?.let { return@withContext it }
        val fileId = row.thumbnailFileId ?: return@withContext null
        thumbPermits.withPermit {
            telegram.downloadFile(settingsStore.activeSlot, fileId, 8, 60_000L)
        }
    }

    /** Viewer: the full file's path when TDLib already has it (remembered for the Gallery), else null. */
    suspend fun existingLocalPath(fileId: Int): String? = withContext(Dispatchers.IO) {
        if (fileId == 0) return@withContext null
        val slot = settingsStore.activeSlot
        val f = telegram.send(slot, org.drinkless.tdlib.TdApi.GetFile(fileId)) as? org.drinkless.tdlib.TdApi.File
            ?: return@withContext null
        val path = f.local.path.takeIf { f.local.isDownloadingCompleted && it.isNotEmpty() && File(it).exists() }
            ?: return@withContext null
        runCatching { accountDatabaseManager.getGalleryDatabase(slot).galleryDao().updateLocalPath(fileId, path) }
        path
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
            val path = telegram.downloadFile(slot, p.telegramFileId, 16, 6 * 3_600_000L) ?: return@withContext RestoreResult.Failed
            paths += path
            onProgress((i + 1).toFloat() / (parts.size + 1))
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val target = createDownloadTarget(row.displayName, row.mimeType) ?: return@withContext RestoreResult.Failed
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
        RestoreResult.Saved("Download/TeleNest/${row.displayName}")
    }

    private interface DownloadTarget {
        fun open(): OutputStream
        fun publish()
        fun discard()
    }

    private fun createDownloadTarget(name: String, mime: String): DownloadTarget? {
        return if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TeleNest")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull() ?: return null
            object : DownloadTarget {
                override fun open(): OutputStream = resolver.openOutputStream(uri, "w") ?: throw java.io.IOException("open")
                override fun publish() {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                }
                override fun discard() {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TeleNest").apply { mkdirs() }
            var file = File(dir, name)
            var i = 1
            while (file.exists()) file = File(dir, "${name.substringBeforeLast('.')} ($i).${name.substringAfterLast('.', "")}".trimEnd('.')).also { i++ }
            val tmp = File(dir, ".${file.name}.part")
            object : DownloadTarget {
                override fun open(): OutputStream = tmp.outputStream()
                override fun publish() {
                    tmp.renameTo(file)
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
                }
                override fun discard() {
                    tmp.delete()
                }
            }
        }
    }
}
