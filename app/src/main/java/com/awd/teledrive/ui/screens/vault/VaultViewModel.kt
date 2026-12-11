package com.awd.teledrive.ui.screens.vault

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.ui.screens.home.FilterType
import com.awd.teledrive.ui.screens.home.SortOrder
import com.awd.teledrive.vault.RecoverySheet
import com.awd.teledrive.vault.SetupDraft
import com.awd.teledrive.vault.SetupResult
import com.awd.teledrive.vault.UnlockResult
import com.awd.teledrive.vault.VaultEntry
import com.awd.teledrive.vault.VaultManager
import com.awd.teledrive.vault.VaultSession
import com.awd.teledrive.vault.VaultTree
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Files and folders inside one folder of the Vault, with what each folder holds (count and size). */
data class VaultFolderStats(val files: Int, val bytes: Long)

/** What the unlock screen shows under the password field. */
sealed interface UnlockMessage {
    data class Wrong(val failedInARow: Int) : UnlockMessage
    data class LockedOut(val untilMillis: Long) : UnlockMessage
    data object Failed : UnlockMessage
    data object RecoveryFailed : UnlockMessage
}

@HiltViewModel
class VaultViewModel @Inject constructor(
    val manager: VaultManager,
    private val session: VaultSession
) : ViewModel() {

    val state = manager.state
    val entries = manager.entries
    val transfers = manager.transfers
    val activeVaultMoveOps = manager.activeVaultMoveOps
    val syncing = manager.syncing
    val events = manager.events

    // ---- browsing -----------------------------------------------------------------------------

    private val _folderId = MutableStateFlow(VaultTree.ROOT)
    val folderId: StateFlow<String> = _folderId.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _sort = MutableStateFlow(SortOrder.DATE)
    val sort: StateFlow<SortOrder> = _sort.asStateFlow()

    private val _ascending = MutableStateFlow(false)
    val ascending: StateFlow<Boolean> = _ascending.asStateFlow()

    private val _filter = MutableStateFlow(FilterType.ALL)
    val filter: StateFlow<FilterType> = _filter.asStateFlow()

    private val _searchOpen = MutableStateFlow(false)
    val searchOpen: StateFlow<Boolean> = _searchOpen.asStateFlow()

    private val _grid = MutableStateFlow(true)
    val grid: StateFlow<Boolean> = _grid.asStateFlow()

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection.asStateFlow()

    private val _showTrash = MutableStateFlow(false)
    val showTrash: StateFlow<Boolean> = _showTrash.asStateFlow()

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    private data class ViewSettings(val sort: SortOrder, val ascending: Boolean, val filter: FilterType)

    private val viewSettings = combine(_sort, _ascending, _filter) { sort, asc, filter -> ViewSettings(sort, asc, filter) }

    /** What the open folder shows, sorted and filtered the same way as the Drive (Home) screen. */
    val visible: StateFlow<List<VaultEntry>> = combine(manager.entries, _folderId, _query, viewSettings) { all, folder, q, view ->
        val base = if (q.isBlank()) {
            VaultTree.children(all, folder)
        } else {
            val needle = q.trim()
            all.filter { VaultTree.isLive(it, all) && it.name.contains(needle, ignoreCase = true) }
        }
        val filtered = when (view.filter) {
            FilterType.ALL -> base
            FilterType.PHOTOS -> base.filter { it is VaultEntry.File && it.isImage }
            FilterType.VIDEOS -> base.filter { it is VaultEntry.File && it.isVideo }
            FilterType.AUDIO -> base.filter { it is VaultEntry.File && it.isAudio }
            FilterType.DOCUMENTS -> base.filter { it is VaultEntry.File && !it.isImage && !it.isVideo && !it.isAudio && !it.isApk() }
            FilterType.APKS -> base.filter { it is VaultEntry.File && it.isApk() }
        }
        val stats = folderStatsOf(all)
        val folders = filtered.filterIsInstance<VaultEntry.Folder>().let { list ->
            val sorted = when (view.sort) {
                SortOrder.NAME -> list.sortedBy { it.name.lowercase() }
                SortOrder.SIZE -> list.sortedBy { stats[it.id]?.bytes ?: 0L }
                SortOrder.DATE -> list.sortedBy { it.created }
            }
            if (view.ascending) sorted else sorted.reversed()
        }
        val files = filtered.filterIsInstance<VaultEntry.File>().let { list ->
            val sorted = when (view.sort) {
                SortOrder.NAME -> list.sortedBy { it.name.lowercase() }
                SortOrder.SIZE -> list.sortedBy { it.size }
                SortOrder.DATE -> list.sortedWith(
                    compareBy<VaultEntry.File> { it.created }
                        .thenBy { it.name.lowercase() }
                        .thenBy { it.id }
                )
            }
            if (view.ascending) sorted else sorted.reversed()
        }
        folders + files
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Files and total size inside every folder (sub-folders included, trash not counted). */
    val folderStats: StateFlow<Map<String, VaultFolderStats>> = manager.entries
        .let { flow -> combine(flow, _folderId) { all, _ -> folderStatsOf(all) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private fun folderStatsOf(all: List<VaultEntry>): Map<String, VaultFolderStats> {
        val out = HashMap<String, VaultFolderStats>()
        all.filterIsInstance<VaultEntry.Folder>().forEach { folder ->
            if (!VaultTree.isLive(folder, all)) return@forEach
            val files = VaultTree.descendants(all, folder.id).filterIsInstance<VaultEntry.File>().filter { !it.isTrashed }
            out[folder.id] = VaultFolderStats(files.size, files.sumOf { it.size })
        }
        return out
    }

    val trash: StateFlow<List<VaultEntry>> = manager.entries
        .let { flow -> combine(flow, _showTrash) { all, _ -> VaultTree.trashRoots(all) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun openFolder(id: String) {
        _folderId.value = id
        _searchOpen.value = false
        _query.value = ""
        _selection.value = emptySet()
    }

    /** One level up. False when already at the top (the caller then leaves the Vault). */
    fun goUp(): Boolean {
        if (_selection.value.isNotEmpty()) {
            _selection.value = emptySet()
            return true
        }
        if (_searchOpen.value || _query.value.isNotEmpty()) {
            _query.value = ""
            _searchOpen.value = false
            return true
        }
        if (_showSettings.value) {
            _showSettings.value = false
            return true
        }
        if (_showTrash.value) {
            _showTrash.value = false
            return true
        }
        val current = _folderId.value
        if (current == VaultTree.ROOT) return false
        val parent = manager.entries.value.firstOrNull { it.id == current }?.parentId ?: VaultTree.ROOT
        _folderId.value = parent
        return true
    }

    fun setQuery(q: String) { _query.value = q }
    fun setSort(s: SortOrder) { _sort.value = s }
    fun toggleAscending() { _ascending.update { !it } }
    fun setFilter(f: FilterType) { _filter.value = f }
    fun setSearchOpen(open: Boolean) {
        _searchOpen.value = open
        if (!open) _query.value = ""
    }
    fun toggleGrid() { _grid.update { !it } }
    fun setShowTrash(show: Boolean) { _showTrash.value = show; _selection.value = emptySet() }
    fun setShowSettings(show: Boolean) { _showSettings.value = show }

    fun toggleSelect(id: String) {
        _selection.update { if (id in it) it - id else it + id }
    }

    fun selectAll() {
        val allIds = visible.value.map { it.id }.toSet()
        _selection.value = if (allIds.isNotEmpty() && allIds.all { it in _selection.value }) emptySet() else allIds
    }

    fun clearSelection() { _selection.value = emptySet() }

    fun selectedEntries(): List<VaultEntry> {
        val ids = _selection.value
        return manager.entries.value.filter { it.id in ids }
    }

    // ---- entering and leaving ---------------------------------------------------------------------

    fun onEnter() {
        session.setScreenOpen(true)
        manager.refreshStatus()
        _lockedUntil.value = manager.lockedUntil()
        if (manager.state.value is com.awd.teledrive.vault.VaultState.Unlocked) {
            viewModelScope.launch { manager.refresh() }
        }
    }

    /** The owner left the Vault: lock it right away. */
    fun leave() {
        session.setScreenOpen(false)
        session.setAllowScreenshots(false)
        manager.lock()
        _folderId.value = VaultTree.ROOT
        _query.value = ""
        _searchOpen.value = false
        _selection.value = emptySet()
        _showTrash.value = false
        _showSettings.value = false
    }

    fun holdLock(hold: Boolean) { session.holdAutoLock = hold }

    fun setAllowScreenshots(allow: Boolean) = session.setAllowScreenshots(allow)

    fun refresh() { viewModelScope.launch { manager.refresh() } }

    // ---- set up -----------------------------------------------------------------------------------

    private val _draft = MutableStateFlow<SetupDraft?>(null)
    val draft: StateFlow<SetupDraft?> = _draft.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _setupError = MutableStateFlow<SetupResult?>(null)
    val setupError: StateFlow<SetupResult?> = _setupError.asStateFlow()

    /**
     * True once finishing was tried with the current draft. From then on its recovery sheet is kept
     * even if the setup is abandoned: a "failed" upload may still have reached Telegram, and then
     * that code is the one that works.
     */
    private var finishTried = false

    fun startSetup(password: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            _setupError.value = null
            finishTried = false
            _draft.value = manager.prepareSetup(password)
            _busy.value = false
        }
    }

    fun backToPassword() {
        _draft.value?.let { d ->
            if (!finishTried) RecoverySheet.discard(d.recoveryCode)
            d.vaultKey.fill(0)
        }
        _draft.value = null
        _setupError.value = null
        finishTried = false
    }

    fun finishSetup() {
        val d = _draft.value ?: return
        if (_busy.value) return
        finishTried = true
        viewModelScope.launch {
            _busy.value = true
            val result = manager.finishSetup(d)
            _busy.value = false
            if (result == SetupResult.OK) {
                RecoverySheet.confirm(d.recoveryCode)
                d.vaultKey.fill(0)
                _draft.value = null
                _setupError.value = null
            } else {
                _setupError.value = result
            }
        }
    }

    override fun onCleared() {
        // Setup left before finishing was tried: that code never works, so its sheet goes too.
        _draft.value?.let { if (!finishTried) RecoverySheet.discard(it.recoveryCode) }
        super.onCleared()
    }

    fun importKeyBackup(bytes: ByteArray) {
        viewModelScope.launch {
            _busy.value = true
            manager.importKeyBackup(bytes)
            _busy.value = false
        }
    }

    // ---- unlock -------------------------------------------------------------------------------------

    private val _unlockMessage = MutableStateFlow<UnlockMessage?>(null)
    val unlockMessage: StateFlow<UnlockMessage?> = _unlockMessage.asStateFlow()

    private val _lockedUntil = MutableStateFlow(0L)
    val lockedUntil: StateFlow<Long> = _lockedUntil.asStateFlow()

    /** Set after wrong passwords when the intruder camera should take a picture; the screen consumes it. */
    private val _captureIntruder = MutableStateFlow(false)
    val captureIntruder: StateFlow<Boolean> = _captureIntruder.asStateFlow()

    fun consumeCapture() { _captureIntruder.value = false }

    fun unlock(password: String) {
        if (_busy.value || password.isEmpty()) return
        viewModelScope.launch {
            _busy.value = true
            handle(manager.unlockWithPassword(password), recovery = false)
            _busy.value = false
        }
    }

    fun recover(code: String, newPassword: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            handle(manager.unlockWithRecovery(code, newPassword), recovery = true)
            _busy.value = false
        }
    }

    private fun handle(result: UnlockResult, recovery: Boolean) {
        when (result) {
            is UnlockResult.Success -> {
                _unlockMessage.value = null
                _lockedUntil.value = 0L
            }
            is UnlockResult.Wrong -> {
                _unlockMessage.value = if (recovery) UnlockMessage.RecoveryFailed else UnlockMessage.Wrong(result.failedInARow)
                _lockedUntil.value = manager.lockedUntil()
                if (result.captureIntruder && manager.intruderEnabled()) _captureIntruder.value = true
            }
            is UnlockResult.LockedOut -> {
                val until = System.currentTimeMillis() + result.remainingMs
                _lockedUntil.value = until
                _unlockMessage.value = UnlockMessage.LockedOut(until)
            }
            is UnlockResult.Failed -> _unlockMessage.value = UnlockMessage.Failed
        }
    }

    fun clearUnlockMessage() { _unlockMessage.value = null }

    fun saveIntruderShot(jpeg: ByteArray?) {
        if (jpeg != null) manager.intruders.save(manager.activeSlotId(), jpeg)
    }

    // ---- file actions -----------------------------------------------------------------------------------

    fun upload(uris: List<Uri>) {
        if (uris.isNotEmpty()) manager.enqueueUploads(uris, _folderId.value)
    }

    fun createFolder(name: String) {
        viewModelScope.launch { manager.createFolder(name, _folderId.value) }
    }

    fun rename(entry: VaultEntry, name: String) {
        viewModelScope.launch { manager.rename(entry, name) }
        _selection.value = emptySet()
    }

    fun moveSelected(target: String) {
        val items = selectedEntries()
        _selection.value = emptySet()
        viewModelScope.launch { manager.move(items, target) }
    }

    fun trashSelected() {
        val items = selectedEntries()
        _selection.value = emptySet()
        viewModelScope.launch { manager.moveToTrash(items) }
    }

    /** Move these items (from a card's menu or the selection) into [target]. */
    fun move(items: List<VaultEntry>, target: String) {
        _selection.value = emptySet()
        if (items.isNotEmpty()) viewModelScope.launch { manager.move(items, target) }
    }

    fun cancelVaultMove(opId: String) {
        manager.cancelVaultMove(opId)
    }

    fun trash(items: List<VaultEntry>) {
        _selection.value = emptySet()
        if (items.isNotEmpty()) viewModelScope.launch { manager.moveToTrash(items) }
    }

    fun restore(items: List<VaultEntry>) {
        viewModelScope.launch { manager.restore(items) }
    }

    fun deleteForever(items: List<VaultEntry>) {
        viewModelScope.launch { manager.deleteForever(items) }
    }

    fun emptyTrash() {
        viewModelScope.launch { manager.emptyTrash() }
    }
}
