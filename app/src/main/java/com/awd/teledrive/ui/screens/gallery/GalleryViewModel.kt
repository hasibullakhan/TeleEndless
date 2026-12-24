package com.awd.teledrive.ui.screens.gallery

import android.net.Uri
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.data.repository.DriveRepository
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.MoveCopyDestination
import com.awd.teledrive.gallery.CaptureSource
import com.awd.teledrive.gallery.CaptureTime
import com.awd.teledrive.gallery.CaptureTimeParser
import com.awd.teledrive.gallery.GalleryEngineState
import com.awd.teledrive.gallery.GalleryLastRun
import com.awd.teledrive.gallery.GalleryPhase
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.GalleryQueueCounts
import com.awd.teledrive.gallery.GalleryRepository
import com.awd.teledrive.gallery.GalleryStopReason
import com.awd.teledrive.gallery.GalleryTimeline
import com.awd.teledrive.gallery.MediaAccess
import com.awd.teledrive.gallery.data.GalleryGridRow
import com.awd.teledrive.gallery.data.GalleryLocalRow
import com.awd.teledrive.gallery.data.GalleryStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.TimeZone
import javax.inject.Inject

@Immutable
data class GalleryHeaderState(
    val overall: GalleryPolicy.Overall = GalleryPolicy.Overall.NOT_SET_UP,
    val counts: GalleryQueueCounts = GalleryQueueCounts(),
    val phase: GalleryPhase = GalleryPhase.IDLE,
    val currentName: String? = null,
    val currentProgress: Float = 0f,
    val speedBps: Long = 0L,
    val mediaAccess: MediaAccess = MediaAccess.FULL,
    val networkMode: GalleryPolicy.NetworkMode = GalleryPolicy.NetworkMode.WIFI_AND_MOBILE,
    /** Why the last pass stopped (only when it stopped because of a problem). */
    val lastProblem: GalleryStopReason? = null,
    val lastError: String? = null
)

/** One tile of the Gallery grid: a cloud backup, or a phone photo/video that is not backed up yet. */
@Immutable
sealed interface GalleryItemUi {
    val key: String
    val displayName: String
    val isVideo: Boolean

    /** In the cloud. [localUri] is the same file on this phone, used for a sharp preview. */
    data class Cloud(val row: GalleryGridRow, val localUri: Uri?) : GalleryItemUi {
        override val key: String get() = "g_${row.chatId}_${row.messageId}"
        override val displayName: String get() = row.displayName
        override val isVideo: Boolean get() = row.isVideo
    }

    /** Only on this phone so far (waiting, uploading, failed or left out by a filter). */
    data class Local(val row: GalleryLocalRow, val uri: Uri) : GalleryItemUi {
        override val key: String get() = "l_${row.sourceKey}"
        override val displayName: String get() = row.displayName
        override val isVideo: Boolean get() = row.isVideo
    }
}

@Immutable
data class GallerySectionUi(
    val key: String,
    val day: CaptureTimeParser.Day?,
    val items: List<GalleryItemUi>
)

@OptIn(FlowPreview::class)
@HiltViewModel
class GalleryViewModel @Inject constructor(
    private val repository: GalleryRepository,
    private val driveRepository: DriveRepository
) : ViewModel() {

    /** Bumped when the screen comes back to the front (permissions or network may have changed). */
    private val tick = MutableStateFlow(0)

    val settings = repository.settings

    /** SHA-256 of every favourite (the same on every phone of the account). */
    val favoriteShas: StateFlow<Set<String>> = repository.favoriteKeys
        .map { keys -> keys.mapTo(HashSet()) { it.substringBeforeLast(':') } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _favoritesOnly = MutableStateFlow(false)
    /** The grid shows only favourites. */
    val favoritesOnly: StateFlow<Boolean> = _favoritesOnly.asStateFlow()

    fun setFavoritesOnly(only: Boolean) {
        if (_favoritesOnly.value == only) return
        clearSelection()
        _favoritesOnly.value = only
    }

    val sections: StateFlow<List<GallerySectionUi>> = combine(repository.gridRows, repository.localRows, favoriteShas, _favoritesOnly) { cloud, local, favs, only ->
        Triple(cloud, local, if (only) favs else null)
    }
        // The queue changes a few times per uploaded file: regroup at most a few times a second.
        .debounce(250L)
        .map { (cloud, local, onlyShas) ->
            val zone = TimeZone.getDefault()
            val items = ArrayList<GalleryItemUi>(cloud.size + local.size)
            cloud.forEach { row ->
                if (onlyShas != null && row.sha256?.lowercase() !in onlyShas) return@forEach
                val uri = row.localMediaId?.let { id -> row.localVolume?.let { v -> repository.phoneUri(v, id, row.localIsVideo) } }
                items += GalleryItemUi.Cloud(row, uri)
            }
            local.forEach { row ->
                if (onlyShas != null && row.sha256?.lowercase() !in onlyShas) return@forEach
                items += GalleryItemUi.Local(row, repository.phoneUri(row.volumeName, row.mediaId, row.isVideo))
            }
            GalleryTimeline.group(items, zone, ::timelineInfoOf).map { GallerySectionUi(it.key, it.day, it.items) }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val itemCount: StateFlow<Int> = sections
        .map { list -> list.sumOf { it.items.size } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** Items in the Gallery trash (the trash button shows only when there are some). */
    val trashCount: StateFlow<Int> = repository.trashItems
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val cloudCount: StateFlow<Int> = repository.gridRows
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val header: StateFlow<GalleryHeaderState> = combine(
        repository.settings,
        repository.queueCounts,
        repository.engineState,
        tick
    ) { s, counts, engine, _ ->
        val access = repository.mediaAccess()
        val mine = engine.slot == s.slot
        val last: GalleryLastRun? = if (mine && engine.lastRunAt > 0L) null else repository.lastRun()
        val stop = if (mine && engine.lastRunAt > 0L) engine.lastStop else last?.stop
        val error = if (mine && engine.lastRunAt > 0L) engine.lastError else last?.error
        GalleryHeaderState(
            overall = GalleryPolicy.overall(
                GalleryPolicy.StatusInput(
                    setupDone = s.setupDone,
                    enabled = s.enabled,
                    hasMediaPermission = access != MediaAccess.NONE,
                    hasOriginalAccess = repository.hasOriginalAccess(),
                    selectionEmpty = s.selection.isEmpty,
                    signedIn = stop != GalleryStopReason.SIGNED_OUT || (mine && engine.running),
                    network = repository.networkDecision(),
                    isRunning = mine && engine.running && counts.waiting > 0,
                    pendingCount = counts.waiting,
                    failedCount = counts.failed,
                    blockedOriginalCount = counts.blockedOriginal,
                    chargingOnly = s.chargingOnly,
                    charging = !s.chargingOnly || repository.isCharging()
                )
            ),
            counts = counts,
            phase = if (mine && engine.running) engine.phase else GalleryPhase.IDLE,
            currentName = engine.currentName.takeIf { mine },
            currentProgress = engine.currentProgress,
            speedBps = if (mine) engine.speedBps else 0L,
            mediaAccess = access,
            networkMode = repository.networkMode(),
            lastProblem = stop?.takeIf { it.isProblem() },
            lastError = error
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryHeaderState())

    /** True once: the account was never set up and has not been sent to setup yet. */
    fun consumeFirstVisitRedirect(): Boolean {
        val s = repository.settings.value
        if (s.setupDone || s.firstVisitHandled) return false
        repository.markFirstVisitHandled()
        return true
    }

    fun onScreenShown() {
        tick.value++
        repository.refreshOnOpen()
    }

    fun refresh() {
        tick.value++
        repository.refreshOnOpen(force = true)
    }

    fun retryFailed() = repository.retryFailed()
    fun backUpNow() = repository.backUpNow()
    fun resume() = repository.setEnabled(true)

    suspend fun thumbnailPath(row: GalleryGridRow): String? = repository.thumbnailPath(row)
    suspend fun currentFileId(row: GalleryGridRow): Int? = repository.currentFileId(row)

    // ---- viewer ---------------------------------------------------------------------------------

    /**
     * The items the viewer swipes through: exactly the grid as it was when a tile was tapped, so
     * the tapped tile is the picture that opens and left/right follow the grid's order.
     */
    var viewerItems: List<GalleryItemUi> = emptyList()
        private set

    fun prepareViewer() {
        viewerItems = sections.value.flatMap { it.items }
    }

    /** Downloads a cloud-only item for the viewer (see [GalleryRepository.downloadForViewer]). */
    suspend fun downloadForViewer(row: GalleryGridRow, onProgress: (Float) -> Unit): String? =
        repository.downloadForViewer(row, onProgress)

    // ---- restoring split videos -----------------------------------------------------------------

    sealed class RestoreUi {
        data object Idle : RestoreUi()
        data class Running(val name: String, val progress: Float) : RestoreUi()
        data class Done(val path: String) : RestoreUi()
        data object Mismatch : RestoreUi()
        data object Failed : RestoreUi()
    }

    private val _restore = MutableStateFlow<RestoreUi>(RestoreUi.Idle)
    val restore: StateFlow<RestoreUi> = _restore.asStateFlow()

    fun restoreToPhone(row: GalleryGridRow) {
        if (_restore.value is RestoreUi.Running) return
        viewModelScope.launch {
            _restore.value = RestoreUi.Running(row.displayName, 0f)
            val result = repository.restoreToPhone(row) { p -> _restore.value = RestoreUi.Running(row.displayName, p) }
            _restore.value = when (result) {
                is GalleryRepository.RestoreResult.Saved -> RestoreUi.Done(result.displayPath)
                GalleryRepository.RestoreResult.Mismatch -> RestoreUi.Mismatch
                GalleryRepository.RestoreResult.Failed -> RestoreUi.Failed
            }
        }
    }

    fun dismissRestore() {
        if (_restore.value !is RestoreUi.Running) _restore.value = RestoreUi.Idle
    }

    // ---- selection and batch actions ------------------------------------------------------------

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    /** Keys of the selected tiles; not empty means the grid is in selection mode. */
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    fun toggleSelected(key: String) {
        _selected.value = _selected.value.let { if (key in it) it - key else it + key }
    }

    fun selectAll() {
        _selected.value = sections.value.flatMap { s -> s.items.map { it.key } }.toSet()
    }

    fun clearSelection() {
        _selected.value = emptySet()
    }

    fun selectedItems(): List<GalleryItemUi> {
        val keys = _selected.value
        return sections.value.flatMap { it.items }.filter { it.key in keys }
    }

    enum class BatchKind { DELETE, COPY, SAVE }

    sealed class BatchUi {
        data object Idle : BatchUi()
        data class Running(val kind: BatchKind, val done: Int, val total: Int) : BatchUi()
        /** [ok] items handled, [skipped] left out (not in the cloud, split, or failed). */
        data class Done(
            val kind: BatchKind,
            val ok: Int,
            val skipped: Int,
            val noSpaceNeeded: Long? = null,
            val noSpaceFree: Long? = null
        ) : BatchUi()
    }

    private val _batch = MutableStateFlow<BatchUi>(BatchUi.Idle)
    val batch: StateFlow<BatchUi> = _batch.asStateFlow()

    fun dismissBatch() {
        if (_batch.value !is BatchUi.Running) _batch.value = BatchUi.Idle
    }

    /** Drive folders for the "Copy to Drive folder" picker. */
    val driveFolders: StateFlow<List<DriveItem.Folder>> = driveRepository.getAllAvailableFolders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun createDriveFolder(name: String, isVirtual: Boolean, parentVirtualId: String, onCreated: (MoveCopyDestination?) -> Unit) =
        driveRepository.createFolderForPicker(name, isVirtual, parentVirtualId, onCreated)

    /**
     * How many of the selected cloud items have no copy on this phone right now (deleting them
     * removes the only copy). Shown in the delete confirmation.
     */
    suspend fun countWithoutPhoneCopy(items: List<GalleryItemUi>): Int =
        items.filterIsInstance<GalleryItemUi.Cloud>().count { !repository.phoneCopyExists(it.localUri) }

    /**
     * Deletes the selected items in TeleNest: cloud backups go to the Gallery trash (deleted from
     * the cloud after 30 days), phone items that are not backed up yet stop being backed up. Both
     * are hidden at once. Phone files are never deleted.
     */
    fun deleteSelected(items: List<GalleryItemUi>) {
        com.awd.teledrive.core.CrashLog.record("delete Gallery grid size=${itemCount.value} count=${items.size} videos=${items.count { it.isVideo }} cloud=${items.count { it is GalleryItemUi.Cloud }}")
        if (_batch.value is BatchUi.Running) return
        val cloud = items.filterIsInstance<GalleryItemUi.Cloud>().map { it.row }
        val local = items.filterIsInstance<GalleryItemUi.Local>().map { it.row }
        clearSelection()
        viewModelScope.launch {
            _batch.value = BatchUi.Running(BatchKind.DELETE, 0, items.size)
            val ok = runCatching { repository.moveToTrash(cloud) }.getOrDefault(0) +
                runCatching { repository.stopBackingUp(local) }.getOrDefault(0)
            _batch.value = BatchUi.Done(BatchKind.DELETE, ok, items.size - ok)
        }
    }

    /**
     * Copies the selected items into a Drive folder. Cloud backups are copied inside Telegram (no
     * upload); phone-only items are uploaded from the phone. Split backups are left out.
     */
    fun copySelectedToDrive(items: List<GalleryItemUi>, destination: MoveCopyDestination) {
        if (_batch.value is BatchUi.Running) return
        clearSelection()
        viewModelScope.launch {
            val total = items.size
            _batch.value = BatchUi.Running(BatchKind.COPY, 0, total)
            val cloud = items.filterIsInstance<GalleryItemUi.Cloud>().filter { it.row.partCount <= 1 }
            val local = items.filterIsInstance<GalleryItemUi.Local>()
            var ok = 0
            if (cloud.isNotEmpty()) {
                val files = cloud.map { c ->
                    DriveItem.File(
                        id = c.row.messageId,
                        parentChatId = c.row.chatId,
                        name = c.row.displayName,
                        size = c.row.byteLength,
                        mimeType = c.row.mimeType,
                        telegramFileId = c.row.telegramFileId,
                        remoteUniqueId = c.row.remoteUniqueId.orEmpty()
                    )
                }
                val copied = kotlinx.coroutines.CompletableDeferred<Int>()
                driveRepository.moveOrCopyItems(files, destination, isCopy = true) { copied.complete(it) }
                ok += kotlinx.coroutines.withTimeoutOrNull(10 * 60_000L) { copied.await() } ?: 0
                _batch.value = BatchUi.Running(BatchKind.COPY, cloud.size, total)
            }
            val chatId = destination.targetChatId.takeUnless { destination.isRoot || it == 0L }
            val virtualId = if (destination.isVirtual && !destination.isRoot) destination.targetVirtualId.ifBlank { "0" } else "0"
            var noSpaceNeeded: Long? = null
            var noSpaceFree: Long? = null
            local.forEachIndexed { i, item ->
                try {
                    val staged = repository.stagePhoneFile(item.uri, item.displayName, item.row.sizeBytes)
                    if (staged != null) {
                        runCatching {
                            driveRepository.uploadFile(staged.absolutePath, item.displayName, chatId, virtualId)
                            ok++
                        }
                    }
                } catch (e: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException) {
                    noSpaceNeeded = e.needed
                    noSpaceFree = e.free
                }
                _batch.value = BatchUi.Running(BatchKind.COPY, cloud.size + i + 1, total)
            }
            _batch.value = BatchUi.Done(BatchKind.COPY, ok, total - ok, noSpaceNeeded, noSpaceFree)
        }
    }

    // ---- favourites -----------------------------------------------------------------------------

    fun isFavorite(item: GalleryItemUi): Boolean = shaOf(item)?.lowercase()?.let { it in favoriteShas.value } == true

    private val _favoriteEvents = MutableSharedFlow<Pair<Boolean, Int>>(extraBufferCapacity = 4)
    /** (made favourite?, how many) after a star action, for a short message. */
    val favoriteEvents: SharedFlow<Pair<Boolean, Int>> = _favoriteEvents.asSharedFlow()

    @Volatile private var favoriteBusy = false

    /**
     * Stars or unstars these items. Phone items that were never read get their bytes read first
     * (the same photo on another phone, or after a reinstall, is then a favourite too).
     */
    fun setFavorite(items: List<GalleryItemUi>, favorite: Boolean) {
        if (items.isEmpty() || favoriteBusy) return
        favoriteBusy = true
        clearSelection()
        viewModelScope.launch {
            try {
                val n = runCatching {
                    repository.setFavorite(
                        items.filterIsInstance<GalleryItemUi.Cloud>().map { it.row },
                        items.filterIsInstance<GalleryItemUi.Local>().map { it.row },
                        favorite
                    )
                }.getOrDefault(0)
                _favoriteEvents.tryEmit(favorite to n)
            } finally {
                favoriteBusy = false
            }
        }
    }

    /** Saves cloud-only items to the phone (Download/TeleEndless). Items already on this phone are left out. */
    fun saveSelectedToPhone(items: List<GalleryItemUi>) {
        if (_batch.value is BatchUi.Running) return
        val rows = items.filterIsInstance<GalleryItemUi.Cloud>().filter { it.localUri == null }.map { it.row }
        clearSelection()
        viewModelScope.launch {
            _batch.value = BatchUi.Running(BatchKind.SAVE, 0, rows.size)
            var ok = 0
            rows.forEachIndexed { i, row ->
                val result = repository.restoreToPhone(row) { }
                if (result is GalleryRepository.RestoreResult.Saved) ok++
                _batch.value = BatchUi.Running(BatchKind.SAVE, i + 1, rows.size)
            }
            _batch.value = BatchUi.Done(BatchKind.SAVE, ok, items.size - ok)
        }
    }

    companion object {
        fun captureOf(row: GalleryGridRow): CaptureTime {
            val source = CaptureSource.fromCode(row.captureSource)
            val capture = if (source == CaptureSource.UNKNOWN || (row.captureLocalMs == null && row.captureInstantMs == null)) CaptureTime.UNKNOWN
            else CaptureTime(row.captureLocalMs, row.captureOffsetMin, row.captureInstantMs, source)
            // Same rule as phone items below, so backing up never moves a picture to another day.
            return CaptureTimeParser.withFileDateFallback(capture, row.fileModifiedMs)
        }

        /**
         * A phone item's date as the phone's own gallery shows it: the capture date, else the file
         * date (exact EXIF dates are read when the file is backed up).
         */
        fun captureOf(row: GalleryLocalRow): CaptureTime =
            CaptureTimeParser.fromDeviceTaken(row.dateTakenMs, row.dateModifiedSec, Build.VERSION.SDK_INT)
                ?: CaptureTimeParser.fromDeviceTaken(row.dateModifiedSec * 1000L, 0L, Build.VERSION.SDK_INT)
                ?: CaptureTime.UNKNOWN

        fun timelineInfo(row: GalleryGridRow) = GalleryTimeline.Info(captureOf(row), row.fileModifiedMs, row.uploadedAt, row.sha256)

        fun timelineInfoOf(item: GalleryItemUi): GalleryTimeline.Info = when (item) {
            is GalleryItemUi.Cloud -> timelineInfo(item.row)
            is GalleryItemUi.Local -> GalleryTimeline.Info(captureOf(item.row), item.row.dateModifiedSec * 1000L, Long.MAX_VALUE, null)
        }

        fun shaOf(item: GalleryItemUi): String? = when (item) {
            is GalleryItemUi.Cloud -> item.row.sha256
            is GalleryItemUi.Local -> item.row.sha256
        }

        fun isLocalWaiting(row: GalleryLocalRow): Boolean = row.status == GalleryStatus.PENDING || row.status == GalleryStatus.UPLOADING
    }
}

/** Stops that the user should see as a problem (not just "nothing to do" or "waiting for Wi-Fi"). */
fun GalleryStopReason.isProblem(): Boolean = when (this) {
    GalleryStopReason.SIGNED_OUT, GalleryStopReason.CHANNEL_UNAVAILABLE, GalleryStopReason.ERROR,
    GalleryStopReason.ACCOUNT_NOT_ACTIVE, GalleryStopReason.NO_PERMISSION -> true
    else -> false
}
