package com.awd.teledrive.ui.screens.vault

import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import coil.compose.AsyncImage
import com.awd.teledrive.R
import com.awd.teledrive.core.FileSharingHelper
import com.awd.teledrive.vault.TransferPhase
import com.awd.teledrive.vault.VaultEntry
import com.awd.teledrive.vault.VaultManager
import com.awd.teledrive.vault.VaultTransfer
import com.awd.teledrive.vault.VaultTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun VaultBrowser(
    viewModel: VaultViewModel,
    onLeave: () -> Unit,
    onOpenVideo: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit
) {
    val showSettings by viewModel.showSettings.collectAsState()
    val showTrash by viewModel.showTrash.collectAsState()
    when {
        showSettings -> VaultSettings(viewModel)
        showTrash -> VaultTrash(viewModel)
        else -> BrowserMain(viewModel, onLeave, onOpenVideo, onOpenPdf, onOpenText)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun BrowserMain(
    viewModel: VaultViewModel,
    onLeave: () -> Unit,
    onOpenVideo: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = viewModel.manager

    val items by viewModel.visible.collectAsState()
    val all by viewModel.entries.collectAsState()
    val grid by viewModel.grid.collectAsState()
    val selection by viewModel.selection.collectAsState()
    val folderId by viewModel.folderId.collectAsState()
    val query by viewModel.query.collectAsState()
    val sort by viewModel.sort.collectAsState()
    val transfers by viewModel.transfers.collectAsState()
    val syncing by viewModel.syncing.collectAsState()

    var searching by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var addOpen by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<VaultEntry?>(null) }
    var showMove by remember { mutableStateOf(false) }
    var confirmTrash by remember { mutableStateOf(false) }
    var imageFile by remember { mutableStateOf<File?>(null) }
    var opening by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<VaultEntry.File?>(null) }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.holdLock(false)
        viewModel.upload(uris)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        viewModel.holdLock(false)
        val file = pendingExport
        pendingExport = null
        if (uri != null && file != null) {
            scope.launch {
                val out = try { context.contentResolver.openOutputStream(uri) } catch (_: Exception) { null }
                if (out != null) manager.exportFile(file, out)
            }
        }
    }

    fun openEntry(entry: VaultEntry) {
        when (entry) {
            is VaultEntry.Folder -> viewModel.openFolder(entry.id)
            is VaultEntry.File -> scope.launch {
                opening = true
                val file = manager.openFile(entry)
                opening = false
                if (file != null) {
                    when {
                        entry.isImage -> imageFile = file
                        entry.isVideo || entry.isAudio -> onOpenVideo(file.absolutePath)
                        entry.isPdf -> onOpenPdf(file.absolutePath)
                        entry.isText -> onOpenText(file.absolutePath)
                        else -> FileSharingHelper.openFileExternally(context, file.absolutePath, entry.mime.ifBlank { "*/*" })
                    }
                }
            }
        }
    }

    val inSelection = selection.isNotEmpty()
    val folderName = (all.firstOrNull { it.id == folderId } as? VaultEntry.Folder)?.name

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    when {
                        inSelection -> Text(stringResource(R.string.vault_selected, selection.size))
                        searching -> OutlinedTextField(
                            value = query,
                            onValueChange = viewModel::setQuery,
                            placeholder = { Text(stringResource(R.string.vault_search)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = {}),
                            modifier = Modifier.fillMaxWidth()
                        )
                        else -> Text(folderName ?: stringResource(R.string.vault_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        when {
                            inSelection -> viewModel.clearSelection()
                            searching -> { searching = false; viewModel.setQuery("") }
                            !viewModel.goUp() -> onLeave()
                        }
                    }) {
                        Icon(
                            if (inSelection) Icons.Default.Close else Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.vault_back)
                        )
                    }
                },
                actions = {
                    if (inSelection) {
                        val selected = viewModel.selectedEntries()
                        IconButton(onClick = { viewModel.selectAll() }) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.vault_select_all)) }
                        if (selected.size == 1) {
                            IconButton(onClick = { renameTarget = selected.first() }) { Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.vault_rename)) }
                            val only = selected.first()
                            if (only is VaultEntry.File) {
                                IconButton(onClick = {
                                    pendingExport = only
                                    viewModel.holdLock(true)
                                    exportLauncher.launch(only.name)
                                    viewModel.clearSelection()
                                }) { Icon(Icons.Default.Download, contentDescription = stringResource(R.string.vault_save_to_phone)) }
                            }
                        }
                        IconButton(onClick = { showMove = true }) { Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = stringResource(R.string.vault_move)) }
                        IconButton(onClick = { confirmTrash = true }) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.vault_delete)) }
                    } else {
                        if (!searching) {
                            IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, contentDescription = stringResource(R.string.vault_search)) }
                        }
                        IconButton(onClick = { viewModel.toggleGrid() }) {
                            Icon(if (grid) Icons.Default.ViewList else Icons.Default.GridView, contentDescription = null)
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, contentDescription = null) }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.vault_sort_date) + if (sort == VaultSort.DATE) "  ✓" else "") },
                                    onClick = { viewModel.setSort(VaultSort.DATE); menuOpen = false }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.vault_sort_name) + if (sort == VaultSort.NAME) "  ✓" else "") },
                                    onClick = { viewModel.setSort(VaultSort.NAME); menuOpen = false }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.vault_sort_size) + if (sort == VaultSort.SIZE) "  ✓" else "") },
                                    onClick = { viewModel.setSort(VaultSort.SIZE); menuOpen = false }
                                )
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(stringResource(R.string.vault_trash)) }, onClick = { menuOpen = false; viewModel.setShowTrash(true) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.vault_refresh)) }, onClick = { menuOpen = false; viewModel.refresh() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.vault_settings)) }, onClick = { menuOpen = false; viewModel.setShowSettings(true) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.vault_lock_now)) }, onClick = { menuOpen = false; onLeave() })
                            }
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (!inSelection) {
                Box {
                    ExtendedFloatingActionButton(
                        onClick = { addOpen = true },
                        icon = { Icon(Icons.Default.Add, contentDescription = null) },
                        text = { Text(stringResource(R.string.vault_add)) }
                    )
                    DropdownMenu(expanded = addOpen, onDismissRequest = { addOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.vault_upload_files)) },
                            leadingIcon = { Icon(Icons.Default.Upload, contentDescription = null) },
                            onClick = {
                                addOpen = false
                                viewModel.holdLock(true)
                                pickFiles.launch(arrayOf("*/*"))
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.vault_new_folder)) },
                            leadingIcon = { Icon(Icons.Default.CreateNewFolder, contentDescription = null) },
                            onClick = { addOpen = false; showNewFolder = true }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (syncing) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            // Path line: Vault / Folder / Subfolder
            val path = VaultTree.path(all, folderId)
            if (path.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { viewModel.openFolder(VaultTree.ROOT) }) { Text(stringResource(R.string.vault_title)) }
                    path.forEach { f ->
                        Text("/", color = MaterialTheme.colorScheme.outline)
                        TextButton(onClick = { viewModel.openFolder(f.id) }) { Text(f.name, maxLines = 1) }
                    }
                }
            }

            if (transfers.isNotEmpty()) {
                TransfersPanel(transfers, onCancel = manager::cancelTransfer, onClear = manager::clearFinishedTransfers)
            }

            if (items.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(56.dp))
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(if (query.isNotBlank()) R.string.vault_no_results else R.string.vault_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else if (grid) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 108.dp),
                    contentPadding = PaddingValues(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(items, key = { it.id }) { entry ->
                        GridCell(
                            entry = entry,
                            selected = entry.id in selection,
                            manager = manager,
                            onClick = { if (inSelection) viewModel.toggleSelect(entry.id) else openEntry(entry) },
                            onLongClick = { viewModel.toggleSelect(entry.id) }
                        )
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(items, key = { it.id }) { entry ->
                        ListRow(
                            entry = entry,
                            selected = entry.id in selection,
                            manager = manager,
                            onClick = { if (inSelection) viewModel.toggleSelect(entry.id) else openEntry(entry) },
                            onLongClick = { viewModel.toggleSelect(entry.id) }
                        )
                    }
                }
            }
        }
    }

    if (opening) {
        Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
            Card {
                Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.vault_opening))
                }
            }
        }
    }

    imageFile?.let { file ->
        Dialog(
            onDismissRequest = { imageFile = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                AsyncImage(model = file, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                IconButton(onClick = { imageFile = null }, modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.vault_close), tint = Color.White)
                }
            }
        }
    }

    if (showNewFolder) {
        NameDialog(
            title = stringResource(R.string.vault_new_folder),
            initial = "",
            confirmLabel = stringResource(R.string.vault_create),
            onDismiss = { showNewFolder = false },
            onConfirm = { viewModel.createFolder(it); showNewFolder = false }
        )
    }

    renameTarget?.let { target ->
        NameDialog(
            title = stringResource(R.string.vault_rename),
            initial = target.name,
            confirmLabel = stringResource(R.string.vault_save),
            onDismiss = { renameTarget = null },
            onConfirm = { viewModel.rename(target, it); renameTarget = null }
        )
    }

    if (confirmTrash) {
        AlertDialog(
            onDismissRequest = { confirmTrash = false },
            title = { Text(stringResource(R.string.vault_trash_confirm_title)) },
            text = { Text(stringResource(R.string.vault_trash_confirm_text, com.awd.teledrive.vault.VaultPolicy.TRASH_DAYS)) },
            confirmButton = {
                TextButton(onClick = { confirmTrash = false; viewModel.trashSelected() }) { Text(stringResource(R.string.vault_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmTrash = false }) { Text(stringResource(R.string.vault_cancel)) } }
        )
    }

    if (showMove) {
        val selected = viewModel.selectedEntries()
        FolderPickerDialog(
            entries = all,
            moving = selected,
            onPick = { showMove = false; viewModel.moveSelected(it) },
            onDismiss = { showMove = false }
        )
    }
}

@Composable
private fun NameDialog(title: String, initial: String, confirmLabel: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(120) },
                singleLine = true,
                label = { Text(stringResource(R.string.vault_name)) },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } }
    )
}

/** Choose the folder to move things into. Folders that are being moved (and what is inside them) are not offered. */
@Composable
private fun FolderPickerDialog(entries: List<VaultEntry>, moving: List<VaultEntry>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val blocked = HashSet<String>()
    moving.forEach { m ->
        if (m is VaultEntry.Folder) {
            blocked.add(m.id)
            VaultTree.descendants(entries, m.id).forEach { blocked.add(it.id) }
        }
    }
    val folders = entries.filterIsInstance<VaultEntry.Folder>()
        .filter { it.id !in blocked && VaultTree.isLive(it, entries) }
        .map { it to VaultTree.path(entries, it.id).size }
        .sortedBy { (f, _) -> VaultTree.path(entries, f.id).joinToString("/") { p -> p.name.lowercase() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_move_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TextButton(onClick = { onPick(VaultTree.ROOT) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.vault_top_level), modifier = Modifier.fillMaxWidth())
                }
                folders.forEach { (folder, depth) ->
                    TextButton(onClick = { onPick(folder.id) }, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth()) {
                            Spacer(Modifier.width((depth * 12).dp))
                            Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } }
    )
}

@Composable
private fun TransfersPanel(transfers: List<VaultTransfer>, onCancel: (String) -> Unit, onClear: () -> Unit) {
    val context = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vault_uploads), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onClear) { Text(stringResource(R.string.vault_clear)) }
            }
            Text(stringResource(R.string.vault_keep_open), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            transfers.takeLast(5).forEach { t ->
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        val phaseText = when (t.phase) {
                            TransferPhase.QUEUED -> stringResource(R.string.vault_phase_queued)
                            TransferPhase.ENCRYPTING -> stringResource(R.string.vault_phase_encrypting)
                            TransferPhase.UPLOADING -> stringResource(R.string.vault_phase_uploading)
                            TransferPhase.DONE -> stringResource(R.string.vault_phase_done)
                            TransferPhase.CANCELLED -> stringResource(R.string.vault_phase_cancelled)
                            TransferPhase.FAILED -> t.error?.let { stringResource(noticeText(it)) } ?: stringResource(R.string.vault_phase_failed)
                        }
                        val sizeText = if (t.totalBytes > 0) Formatter.formatShortFileSize(context, t.totalBytes) else ""
                        Text("$phaseText  $sizeText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (t.phase == TransferPhase.ENCRYPTING || t.phase == TransferPhase.UPLOADING) {
                            val fraction = if (t.totalBytes > 0) (t.doneBytes.toFloat() / t.totalBytes).coerceIn(0f, 1f) else 0f
                            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                        }
                    }
                    if (t.phase == TransferPhase.QUEUED || t.phase == TransferPhase.ENCRYPTING || t.phase == TransferPhase.UPLOADING) {
                        IconButton(onClick = { onCancel(t.id) }) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.vault_cancel)) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun entryIcon(entry: VaultEntry) = when (entry) {
    is VaultEntry.Folder -> Icons.Default.Folder
    is VaultEntry.File -> when {
        entry.isImage -> Icons.Default.Image
        entry.isVideo -> Icons.Default.Movie
        entry.isAudio -> Icons.Default.AudioFile
        entry.isPdf -> Icons.Default.PictureAsPdf
        entry.isText -> Icons.Default.Description
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
}

/** The preview picture of a file (decrypted from this phone, or made from the cloud copy), else its icon. */
@Composable
internal fun EntryThumb(entry: VaultEntry, manager: VaultManager, modifier: Modifier, iconSize: Int = 40) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, entry.id) {
        val file = entry as? VaultEntry.File
        if (file != null && (file.isImage || file.isVideo)) {
            val bytes = manager.thumbnail(file)
            value = if (bytes == null) null else withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
        }
    }
    val shown = bitmap
    Box(modifier, contentAlignment = Alignment.Center) {
        if (shown != null) {
            Image(bitmap = shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                entryIcon(entry),
                contentDescription = null,
                tint = if (entry is VaultEntry.Folder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(iconSize.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridCell(entry: VaultEntry, selected: Boolean, manager: VaultManager, onClick: () -> Unit, onLongClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Box(Modifier.fillMaxSize()) {
            EntryThumb(entry, manager, Modifier.fillMaxSize(), iconSize = 48)
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 6.dp, vertical = 3.dp)
            )
            if (selected) {
                Box(Modifier.fillMaxSize().background(Color(0x553366FF)))
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListRow(entry: VaultEntry, selected: Boolean, manager: VaultManager, onClick: () -> Unit, onLongClick: () -> Unit) {
    val context = LocalContext.current
    val date = remember(entry.created) {
        if (entry.created > 0) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(entry.created * 1000L)) else ""
    }
    ListItem(
        leadingContent = { EntryThumb(entry, manager, Modifier.size(48.dp), iconSize = 28) },
        headlineContent = { Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val size = (entry as? VaultEntry.File)?.let { Formatter.formatShortFileSize(context, it.size) } ?: ""
            Text(listOf(size, date).filter { it.isNotEmpty() }.joinToString("  ·  "))
        },
        trailingContent = { if (selected) Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    )
}
