package com.awd.teledrive.ui.screens.gallery

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.gallery.CaptureSource
import com.awd.teledrive.gallery.CaptureTime
import com.awd.teledrive.gallery.GalleryEngineState
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.GalleryQueueCounts
import com.awd.teledrive.gallery.GalleryRepository
import com.awd.teledrive.gallery.GalleryStopReason
import com.awd.teledrive.gallery.GalleryTimeline
import com.awd.teledrive.gallery.MediaAccess
import com.awd.teledrive.gallery.data.GalleryGridRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    val currentName: String? = null,
    val currentProgress: Float = 0f,
    val mediaAccess: MediaAccess = MediaAccess.FULL,
    val wifiOnly: Boolean = true
)

@Immutable
data class GallerySectionUi(
    val key: String,
    val day: com.awd.teledrive.gallery.CaptureTimeParser.Day?,
    val items: List<GalleryGridRow>
)

@HiltViewModel
class GalleryViewModel @Inject constructor(
    private val repository: GalleryRepository
) : ViewModel() {

    /** Bumped when the screen comes back to the front (permissions or network may have changed). */
    private val tick = MutableStateFlow(0)

    val settings = repository.settings

    val sections: StateFlow<List<GallerySectionUi>> = repository.gridRows
        .map { rows ->
            val zone = TimeZone.getDefault()
            GalleryTimeline.group(rows, zone, ::timelineInfo).map { GallerySectionUi(it.key, it.day, it.items) }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val itemCount: StateFlow<Int> = sections
        .map { list -> list.sumOf { it.items.size } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val header: StateFlow<GalleryHeaderState> = combine(
        repository.settings,
        repository.queueCounts,
        repository.engineState,
        tick
    ) { s, counts, engine, _ ->
        val access = repository.mediaAccess()
        GalleryHeaderState(
            overall = GalleryPolicy.overall(
                GalleryPolicy.StatusInput(
                    setupDone = s.setupDone,
                    enabled = s.enabled,
                    hasMediaPermission = access != MediaAccess.NONE,
                    hasOriginalAccess = repository.hasOriginalAccess(),
                    selectionEmpty = s.selection.isEmpty,
                    signedIn = !(engine.slot == s.slot && engine.lastStop == GalleryStopReason.SIGNED_OUT),
                    network = repository.networkDecision(),
                    isRunning = isUploading(engine, s.slot),
                    pendingCount = counts.waiting,
                    failedCount = counts.failed,
                    blockedOriginalCount = counts.blockedOriginal
                )
            ),
            counts = counts,
            currentName = engine.currentName.takeIf { engine.slot == s.slot },
            currentProgress = engine.currentProgress,
            mediaAccess = access,
            wifiOnly = repository.wifiOnly()
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryHeaderState())

    private fun isUploading(engine: GalleryEngineState, slot: String) = engine.running && engine.slot == slot && engine.currentName != null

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

    companion object {
        fun captureOf(row: GalleryGridRow): CaptureTime {
            val source = CaptureSource.fromCode(row.captureSource)
            return if (source == CaptureSource.UNKNOWN || (row.captureLocalMs == null && row.captureInstantMs == null)) CaptureTime.UNKNOWN
            else CaptureTime(row.captureLocalMs, row.captureOffsetMin, row.captureInstantMs, source)
        }

        fun timelineInfo(row: GalleryGridRow) = GalleryTimeline.Info(captureOf(row), row.fileModifiedMs, row.uploadedAt, row.sha256)
    }
}
