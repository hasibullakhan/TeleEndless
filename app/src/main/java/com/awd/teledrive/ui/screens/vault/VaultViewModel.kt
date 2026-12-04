package com.awd.teledrive.ui.screens.vault

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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

enum class VaultSort { DATE, NAME, SIZE }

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
    val syncing = manager.syncing
    val events = manager.events

    // ---- browsing -----------------------------------------------------------------------------

    private val _folderId = MutableStateFlow(VaultTree.ROOT)
    val folderId: StateFlow<String> = _folderId.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _sort = MutableStateFlow(VaultSort.DATE)
    val sort: StateFlow<VaultSort> = _sort.asStateFlow()

    private val _grid = MutableStateFlow(true)
    val grid: StateFlow<Boolean> = _grid.asStateFlow()

    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection.asStateFlow()

    private val _showTrash = MutableStateFlow(false)
    val showTrash: StateFlow<Boolean> = _showTrash.asStateFlow()

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    val visible: StateFlow<List<VaultEntry>> = combine(manager.entries, _folderId, _query, _sort) { all, folder, q, sort ->
        val base = if (q.isBlank()) {
            VaultTree.children(all, folder)
        } else {
            val needle = q.trim()
            all.filter { VaultTree.isLive(it, all) && it.name.contains(needle, ignoreCase = true) }
        }
        val folders = base.filterIsInstance<VaultEntry.Folder>().sortedBy { it.name.lowercase() }
        val files = base.filterIsInstance<VaultEntry.File>().let { list ->
            when (sort) {
                VaultSort.NAME -> list.sortedBy { it.name.lowercase() }
                VaultSort.SIZE -> list.sortedByDescending { it.size }
                VaultSort.DATE -> list.sortedByDescending { it.created }
            }
        }
        folders + files
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val trash: StateFlow<List<VaultEntry>> = manager.entries
        .let { flow -> combine(flow, _showTrash) { all, _ -> VaultTree.trashRoots(all) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun openFolder(id: String) {
        _folderId.value = id
        _query.value = ""
        _selection.value = emptySet()
    }

    /** One level up. False when already at the top (the caller then leaves the Vault). */
    fun goUp(): Boolean {
        if (_selection.value.isNotEmpty()) {
            _selection.value = emptySet()
            return true
        }
        if (_query.value.isNotEmpty()) {
            _query.value = ""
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
    fun setSort(s: VaultSort) { _sort.value = s }
    fun toggleGrid() { _grid.update { !it } }
    fun setShowTrash(show: Boolean) { _showTrash.value = show; _selection.value = emptySet() }
    fun setShowSettings(show: Boolean) { _showSettings.value = show }

    fun toggleSelect(id: String) {
        _selection.update { if (id in it) it - id else it + id }
    }

    fun selectAll() {
        _selection.value = visible.value.map { it.id }.toSet()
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

    fun startSetup(password: String) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            _setupError.value = null
            _draft.value = manager.prepareSetup(password)
            _busy.value = false
        }
    }

    fun backToPassword() {
        _draft.value?.vaultKey?.fill(0)
        _draft.value = null
        _setupError.value = null
    }

    fun finishSetup() {
        val d = _draft.value ?: return
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            val result = manager.finishSetup(d)
            _busy.value = false
            if (result == SetupResult.OK) {
                d.vaultKey.fill(0)
                _draft.value = null
                _setupError.value = null
            } else {
                _setupError.value = result
            }
        }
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
