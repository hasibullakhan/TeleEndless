package com.awd.teledrive.ui.screens.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.gallery.GalleryEngineState
import com.awd.teledrive.gallery.GalleryLastRun
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.GalleryQueueCounts
import com.awd.teledrive.gallery.GalleryRepository
import com.awd.teledrive.gallery.GallerySlotSettings
import com.awd.teledrive.gallery.MediaAccess
import com.awd.teledrive.gallery.PhoneFolder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Gallery backup settings. Before setup is finished the choices are a draft that is saved only
 * with "Start backup" (Back or "Not now" leave nothing behind). After setup, changes apply at once.
 */
@HiltViewModel
class GalleryBackupViewModel @Inject constructor(
    private val repository: GalleryRepository
) : ViewModel() {

    val settings: StateFlow<GallerySlotSettings> = repository.settings

    val counts: StateFlow<GalleryQueueCounts> = repository.queueCounts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), GalleryQueueCounts())

    private val _folders = MutableStateFlow<List<PhoneFolder>>(emptyList())
    val folders: StateFlow<List<PhoneFolder>> = _folders.asStateFlow()

    private val _loadingFolders = MutableStateFlow(false)
    val loadingFolders: StateFlow<Boolean> = _loadingFolders.asStateFlow()

    private val _access = MutableStateFlow(repository.mediaAccess())
    val access: StateFlow<MediaAccess> = _access.asStateFlow()

    private val _originalAccess = MutableStateFlow(repository.hasOriginalAccess())
    val originalAccess: StateFlow<Boolean> = _originalAccess.asStateFlow()

    private val _wifiOnly = MutableStateFlow(repository.wifiOnly())
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    /** Live state of the backup (current file, speed, phase). */
    val engineState: StateFlow<GalleryEngineState> = repository.engineState

    /** Sizes of the Gallery trash and of the "Backup stopped" list (rows in "Deleted items"). */
    val trashCount: StateFlow<Int> = repository.trashItems
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val stoppedCount: StateFlow<Int> = repository.removedRows
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val lastBackupAt: StateFlow<Long> = repository.lastBackupAt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    private val _lastRun = MutableStateFlow(repository.lastRun())
    val lastRun: StateFlow<GalleryLastRun> = _lastRun.asStateFlow()

    private val _remainingBytes = MutableStateFlow(0L)
    val remainingBytes: StateFlow<Long> = _remainingBytes.asStateFlow()

    // Draft used only while setup is not finished.
    private val _draftMode = MutableStateFlow(repository.settings.value.mode)
    val draftMode: StateFlow<GalleryPolicy.FolderMode> = _draftMode.asStateFlow()
    private val _draftSelection = MutableStateFlow(repository.settings.value.selectedBuckets)
    val draftSelection: StateFlow<Set<String>> = _draftSelection.asStateFlow()
    private var draftTouched = false

    val isSetup: Boolean get() = repository.settings.value.setupDone

    init {
        refreshPermissions()
        viewModelScope.launch {
            while (true) {
                _remainingBytes.value = repository.remainingBytes()
                _lastRun.value = repository.lastRun()
                delay(5_000L)
            }
        }
    }

    fun refreshPermissions() {
        _access.value = repository.mediaAccess()
        _originalAccess.value = repository.hasOriginalAccess()
        _wifiOnly.value = repository.wifiOnly()
    }

    fun permissionsToRequest(): Array<String> = repository.permissionsToRequest()

    /** Re-reads permissions and folders (after a permission dialog or coming back from system settings). */
    fun refresh() {
        refreshPermissions()
        viewModelScope.launch {
            _loadingFolders.value = true
            val list = runCatching { repository.listFolders() }.getOrDefault(emptyList())
            _folders.value = list
            _loadingFolders.value = false
            if (!isSetup && !draftTouched && _draftSelection.value.isEmpty()) {
                // Suggest the camera folder; nothing is saved until the user starts the backup.
                _draftSelection.value = repository.defaultCameraBuckets(list)
            }
        }
    }

    fun setMode(mode: GalleryPolicy.FolderMode) {
        if (isSetup) {
            val s = settings.value
            repository.saveSetup(s.enabled, mode, s.selectedBuckets)
        } else {
            draftTouched = true
            _draftMode.value = mode
        }
    }

    fun toggleFolder(bucketKey: String) {
        if (isSetup) {
            val s = settings.value
            val next = if (bucketKey in s.selectedBuckets) s.selectedBuckets - bucketKey else s.selectedBuckets + bucketKey
            repository.saveSetup(s.enabled, s.mode, next)
        } else {
            draftTouched = true
            val cur = _draftSelection.value
            _draftSelection.value = if (bucketKey in cur) cur - bucketKey else cur + bucketKey
        }
    }

    /** Finishes setup and turns backup on. */
    fun startBackup() {
        repository.saveSetup(enabled = true, mode = _draftMode.value, buckets = _draftSelection.value)
    }

    fun setEnabled(enabled: Boolean) = repository.setEnabled(enabled)
    fun setNetworkMode(mode: GalleryPolicy.NetworkMode) = repository.setNetworkMode(mode)
    fun setChargingOnly(only: Boolean) = repository.setChargingOnly(only)
    fun setLocation(location: com.awd.teledrive.gallery.GalleryLocation) = repository.setLocation(location)
    fun setMediaTypes(types: GalleryPolicy.MediaTypes) = repository.setMediaTypes(types)
    fun setOnlyNew(only: Boolean) = repository.setOnlyNew(only)

    /** The network choice in effect (the old shared Wi-Fi setting until one is picked here). */
    fun networkMode(s: GallerySlotSettings): GalleryPolicy.NetworkMode = s.effectiveNetworkMode(repository.wifiOnly())
    // ---- duplicate copies in the cloud ----

    sealed interface DuplicatesUi {
        data object Idle : DuplicatesUi
        data object Checking : DuplicatesUi
        data object NotReadable : DuplicatesUi
        data object NoneFound : DuplicatesUi
        data class Found(val plan: com.awd.teledrive.gallery.GalleryBackupEngine.DuplicatePlan) : DuplicatesUi
        data object Removing : DuplicatesUi
        data object Busy : DuplicatesUi
        data class Done(val files: Int) : DuplicatesUi
    }

    private val _duplicates = MutableStateFlow<DuplicatesUi>(DuplicatesUi.Idle)
    val duplicates: StateFlow<DuplicatesUi> = _duplicates.asStateFlow()

    fun checkDuplicates() {
        if (_duplicates.value == DuplicatesUi.Checking || _duplicates.value == DuplicatesUi.Removing) return
        _duplicates.value = DuplicatesUi.Checking
        viewModelScope.launch {
            val plan = runCatching { repository.findDuplicates() }.getOrNull()
            _duplicates.value = when {
                plan == null -> DuplicatesUi.NotReadable
                plan.messages.isEmpty() -> DuplicatesUi.NoneFound
                else -> DuplicatesUi.Found(plan)
            }
        }
    }

    fun removeDuplicates(plan: com.awd.teledrive.gallery.GalleryBackupEngine.DuplicatePlan) {
        _duplicates.value = DuplicatesUi.Removing
        viewModelScope.launch {
            val n = runCatching { repository.removeDuplicates(plan) }.getOrNull()
            _duplicates.value = if (n == null) DuplicatesUi.Busy else DuplicatesUi.Done(plan.files)
        }
    }

    fun dismissDuplicates() {
        if (_duplicates.value != DuplicatesUi.Checking && _duplicates.value != DuplicatesUi.Removing) _duplicates.value = DuplicatesUi.Idle
    }

    fun retryFailed() = repository.retryFailed()
    fun backUpNow() = repository.backUpNow()
}
