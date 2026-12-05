package com.awd.teledrive.ui.screens.gallery

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.awd.teledrive.R
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.GalleryRepository
import com.awd.teledrive.gallery.GalleryTrashItem
import com.awd.teledrive.gallery.data.GalleryGridRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

// ---- view models --------------------------------------------------------------------------------

/** A trashed Gallery item as a grid tile. */
@Immutable
data class GalleryTrashUi(val item: GalleryTrashItem, val tile: GalleryItemUi.Cloud) {
    val key: String get() = item.key
}

@HiltViewModel
class GalleryTrashViewModel @Inject constructor(
    private val repository: GalleryRepository
) : ViewModel() {

    val items: StateFlow<List<GalleryTrashUi>?> = repository.trashItems
        .map { list ->
            list.map { t ->
                val row = t.row
                val uri = row.localMediaId?.let { id -> row.localVolume?.let { v -> repository.phoneUri(v, id, row.localIsVideo) } }
                GalleryTrashUi(t, GalleryItemUi.Cloud(row, uri))
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    /** True while items are being deleted from the cloud. */
    private val _working = MutableStateFlow(false)
    val working: StateFlow<Boolean> = _working.asStateFlow()

    sealed class Result {
        data class Restored(val count: Int) : Result()
        data class Deleted(val count: Int, val failed: Int) : Result()
    }

    private val _result = MutableStateFlow<Result?>(null)
    val result: StateFlow<Result?> = _result.asStateFlow()

    fun consumeResult() {
        _result.value = null
    }

    fun toggle(key: String) {
        _selected.value = _selected.value.let { if (key in it) it - key else it + key }
    }

    fun selectAll() {
        _selected.value = items.value.orEmpty().map { it.key }.toSet()
    }

    fun clearSelection() {
        _selected.value = emptySet()
    }

    fun selectedItems(): List<GalleryTrashUi> {
        val keys = _selected.value
        return items.value.orEmpty().filter { it.key in keys }
    }

    suspend fun thumbnailPath(row: GalleryGridRow): String? = repository.thumbnailPath(row)
    suspend fun currentFileId(row: GalleryGridRow): Int? = repository.currentFileId(row)

    /** How many of [items] have no copy on this phone right now (deleting them loses them for good). */
    suspend fun countWithoutPhoneCopy(items: List<GalleryTrashUi>): Int =
        items.count { !repository.phoneCopyExists(it.tile.localUri) }

    fun restore(items: List<GalleryTrashUi>) {
        clearSelection()
        viewModelScope.launch {
            val n = runCatching { repository.restoreFromTrash(items.map { it.item }) }.getOrDefault(0)
            _result.value = Result.Restored(n)
        }
    }

    /** Deletes [items] from the cloud now; null means everything in the trash. */
    fun deleteNow(items: List<GalleryTrashUi>?) {
        if (_working.value) return
        clearSelection()
        val total = items?.size ?: this.items.value.orEmpty().size
        viewModelScope.launch {
            _working.value = true
            val n = runCatching {
                if (items == null) repository.emptyTrash() else repository.deleteFromTrashNow(items.map { it.item })
            }.getOrDefault(0)
            _working.value = false
            _result.value = Result.Deleted(n, (total - n).coerceAtLeast(0))
        }
    }
}

@HiltViewModel
class GalleryStoppedViewModel @Inject constructor(
    private val repository: GalleryRepository
) : ViewModel() {

    val items: StateFlow<List<GalleryItemUi.Local>?> = repository.removedRows
        .map { rows -> rows.map { GalleryItemUi.Local(it, repository.phoneUri(it.volumeName, it.mediaId, it.isVideo)) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _done = MutableStateFlow<Int?>(null)
    val done: StateFlow<Int?> = _done.asStateFlow()

    fun consumeDone() {
        _done.value = null
    }

    fun toggle(key: String) {
        _selected.value = _selected.value.let { if (key in it) it - key else it + key }
    }

    fun selectAll() {
        _selected.value = items.value.orEmpty().map { it.key }.toSet()
    }

    fun clearSelection() {
        _selected.value = emptySet()
    }

    fun backUpAgainSelected() {
        val keys = _selected.value
        val rows = items.value.orEmpty().filter { it.key in keys }.map { it.row }
        clearSelection()
        viewModelScope.launch {
            _done.value = runCatching { repository.backUpAgain(rows) }.getOrDefault(0)
        }
    }
}

// ---- trash screen -------------------------------------------------------------------------------

/**
 * The Gallery trash: items deleted in TeleNest wait here for 30 days before their cloud backups are
 * deleted. Restore puts them back in the Gallery; "Delete now" deletes them from the cloud at once.
 * Phone files are never touched. The trash is kept on this phone only.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryTrashScreen(onBack: () -> Unit, viewModel: GalleryTrashViewModel = hiltViewModel()) {
    val items by viewModel.items.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val working by viewModel.working.collectAsState()
    val result by viewModel.result.collectAsState()
    val context = LocalContext.current
    val selectionMode = selected.isNotEmpty()
    // Null: nothing to confirm. Empty list: the whole trash.
    var confirmDelete by remember { mutableStateOf<List<GalleryTrashUi>?>(null) }
    var confirmAll by remember { mutableStateOf(false) }

    BackHandler(enabled = selectionMode) { viewModel.clearSelection() }

    result?.let { r ->
        val text = when (r) {
            is GalleryTrashViewModel.Result.Restored -> pluralStringResource(R.plurals.gallery_trash_restored, r.count, r.count)
            is GalleryTrashViewModel.Result.Deleted ->
                pluralStringResource(R.plurals.gallery_trash_deleted, r.count, r.count) +
                    if (r.failed > 0) "\n" + stringResource(R.string.gallery_trash_delete_failed) else ""
        }
        val long = r is GalleryTrashViewModel.Result.Deleted && r.failed > 0
        androidx.compose.runtime.LaunchedEffect(r) {
            Toast.makeText(context, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            viewModel.consumeResult()
        }
    }

    if (working) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.gallery_trash_working)) },
            text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
            confirmButton = {}
        )
    }

    val pending = confirmDelete ?: if (confirmAll) items.orEmpty() else null
    if (pending != null) {
        val cloudOnly by produceState<Int?>(initialValue = null, pending) { value = viewModel.countWithoutPhoneCopy(pending) }
        var understood by remember(pending) { mutableStateOf(false) }
        val needsAck = (cloudOnly ?: 0) > 0
        val dismiss = {
            confirmDelete = null
            confirmAll = false
        }
        AlertDialog(
            onDismissRequest = dismiss,
            icon = { Icon(Icons.Default.DeleteForever, null) },
            title = { Text(pluralStringResource(R.plurals.gallery_trash_delete_title, pending.size, pending.size)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.gallery_trash_delete_message))
                    if (needsAck) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            stringResource(R.string.gallery_delete_cloud_only_warning, cloudOnly ?: 0),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { understood = !understood }
                                .padding(top = 8.dp)
                        ) {
                            Checkbox(checked = understood, onCheckedChange = { understood = it })
                            Text(stringResource(R.string.gallery_delete_cloud_only_ack))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pending.isNotEmpty() && cloudOnly != null && (!needsAck || understood),
                    onClick = {
                        viewModel.deleteNow(if (confirmAll) null else pending)
                        dismiss()
                    }
                ) { Text(stringResource(R.string.gallery_trash_delete_now), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } }
        )
    }

    Scaffold(
        topBar = {
            if (selectionMode) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = viewModel::clearSelection) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel)) }
                    },
                    title = { Text(pluralStringResource(R.plurals.gallery_selected_count, selected.size, selected.size), fontWeight = FontWeight.SemiBold) },
                    actions = {
                        IconButton(onClick = viewModel::selectAll) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.gallery_select_all)) }
                        IconButton(onClick = { viewModel.restore(viewModel.selectedItems()) }) {
                            Icon(Icons.Default.Restore, contentDescription = stringResource(R.string.gallery_trash_restore))
                        }
                        IconButton(onClick = { confirmDelete = viewModel.selectedItems() }) {
                            Icon(Icons.Default.DeleteForever, contentDescription = stringResource(R.string.gallery_trash_delete_now))
                        }
                    },
                    modifier = Modifier.statusBarsPadding(),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                )
            } else {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) }
                    },
                    title = { Text(stringResource(R.string.gallery_trash_title), fontWeight = FontWeight.SemiBold) },
                    actions = {
                        if (!items.isNullOrEmpty()) {
                            TextButton(onClick = { confirmAll = true }) {
                                Text(stringResource(R.string.gallery_trash_empty_action), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    },
                    modifier = Modifier.statusBarsPadding()
                )
            }
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            contentPadding = PaddingValues(start = 6.dp, top = 4.dp, end = 6.dp, bottom = padding.calculateBottomPadding() + 24.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            item(key = "info", span = { GridItemSpan(maxLineSpan) }) {
                GalleryNote(Icons.Default.Info, stringResource(R.string.gallery_trash_info))
            }
            val list = items
            if (list != null && list.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    GalleryEmptyNote(Icons.Default.DeleteOutline, stringResource(R.string.gallery_trash_empty))
                }
            }
            items(items = list.orEmpty(), key = { it.key }) { t ->
                val now = System.currentTimeMillis()
                val days = GalleryPolicy.trashDaysLeft(t.item.entry.trashedAt, now)
                GalleryTile(
                    item = t.tile,
                    loadThumbnail = viewModel::thumbnailPath,
                    resolveFileId = viewModel::currentFileId,
                    selectionMode = true,
                    isSelected = t.key in selected,
                    onClick = { viewModel.toggle(t.key) },
                    onLongClick = { viewModel.toggle(t.key) },
                    footer = if (days > 0) pluralStringResource(R.plurals.gallery_trash_days_left, days, days) else stringResource(R.string.gallery_trash_due)
                )
            }
        }
    }
}

// ---- "Backup stopped" screen ----------------------------------------------------------------------

/**
 * Phone photos and videos the user deleted in TeleNest or chose not to back up. They are still on
 * the phone; "Back up again" puts them back in the queue.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryStoppedScreen(onBack: () -> Unit, viewModel: GalleryStoppedViewModel = hiltViewModel()) {
    val items by viewModel.items.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val done by viewModel.done.collectAsState()
    val context = LocalContext.current
    val selectionMode = selected.isNotEmpty()

    BackHandler(enabled = selectionMode) { viewModel.clearSelection() }

    done?.let { n ->
        val text = pluralStringResource(R.plurals.gallery_back_up_again_done, n, n)
        androidx.compose.runtime.LaunchedEffect(n) {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
            viewModel.consumeDone()
        }
    }

    Scaffold(
        topBar = {
            if (selectionMode) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = viewModel::clearSelection) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel)) }
                    },
                    title = { Text(pluralStringResource(R.plurals.gallery_selected_count, selected.size, selected.size), fontWeight = FontWeight.SemiBold) },
                    actions = {
                        IconButton(onClick = viewModel::selectAll) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.gallery_select_all)) }
                        TextButton(onClick = viewModel::backUpAgainSelected) {
                            Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.gallery_back_up_again))
                        }
                    },
                    modifier = Modifier.statusBarsPadding(),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                )
            } else {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) }
                    },
                    title = { Text(stringResource(R.string.gallery_stopped_title), fontWeight = FontWeight.SemiBold) },
                    actions = {
                        if (!items.isNullOrEmpty()) {
                            IconButton(onClick = viewModel::selectAll) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.gallery_select_all)) }
                        }
                    },
                    modifier = Modifier.statusBarsPadding()
                )
            }
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            contentPadding = PaddingValues(start = 6.dp, top = 4.dp, end = 6.dp, bottom = padding.calculateBottomPadding() + 24.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            item(key = "info", span = { GridItemSpan(maxLineSpan) }) {
                GalleryNote(Icons.Default.Info, stringResource(R.string.gallery_stopped_info))
            }
            val list = items
            if (list != null && list.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    GalleryEmptyNote(Icons.Default.CloudOff, stringResource(R.string.gallery_stopped_empty))
                }
            }
            items(items = list.orEmpty(), key = { it.key }) { item ->
                GalleryTile(
                    item = item,
                    loadThumbnail = { null },
                    resolveFileId = { null },
                    selectionMode = true,
                    isSelected = item.key in selected,
                    onClick = { viewModel.toggle(item.key) },
                    onLongClick = { viewModel.toggle(item.key) },
                    showLocalBadge = false
                )
            }
        }
    }
}

// ---- small shared pieces --------------------------------------------------------------------------

@Composable
private fun GalleryNote(icon: ImageVector, text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp)
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GalleryEmptyNote(icon: ImageVector, text: String) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(44.dp), tint = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** A settings row that opens another screen. */
@Composable
internal fun GalleryLinkRow(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
