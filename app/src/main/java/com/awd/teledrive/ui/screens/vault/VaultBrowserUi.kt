package com.awd.teledrive.ui.screens.vault

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PermMedia
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import coil.compose.AsyncImage
import com.awd.teledrive.R
import com.awd.teledrive.core.FileSharingHelper
import com.awd.teledrive.data.repository.TransferBatchSummary
import com.awd.teledrive.ui.screens.home.FilterSortRow
import com.awd.teledrive.ui.screens.home.GoogleDriveFolderIcon
import com.awd.teledrive.ui.screens.home.GoogleDriveSectionHeader
import com.awd.teledrive.ui.screens.home.NewActionItem
import com.awd.teledrive.vault.TransferPhase
import com.awd.teledrive.vault.VaultEntry
import com.awd.teledrive.vault.VaultManager
import com.awd.teledrive.vault.VaultPolicy
import com.awd.teledrive.vault.VaultTransfer
import com.awd.teledrive.vault.VaultTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

// The Vault browser looks and works like the Drive (Home) file manager: same top bar, path chips,
// filter / sort row, folder and file cards, "New" button and upload banner. Only the data is different:
// everything here is decrypted on this phone, and previews are kept in memory only (never in Coil's disk cache).

/** Gray of the Drive's virtual folders, so Vault folders look the same. */
private val VaultFolderColor = Color(0xFF5F6368)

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
    // Decoded previews, kept only while the Vault is open (freed when it locks and this screen goes away).
    val thumbCache = remember { mutableStateMapOf<String, ImageBitmap>() }
    when {
        showSettings -> VaultSettings(viewModel)
        showTrash -> VaultTrash(viewModel)
        else -> BrowserMain(viewModel, thumbCache, onLeave, onOpenVideo, onOpenPdf, onOpenText)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserMain(
    viewModel: VaultViewModel,
    thumbCache: SnapshotStateMap<String, ImageBitmap>,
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
    val stats by viewModel.folderStats.collectAsState()
    val grid by viewModel.grid.collectAsState()
    val selection by viewModel.selection.collectAsState()
    val folderId by viewModel.folderId.collectAsState()
    val query by viewModel.query.collectAsState()
    val searchOpen by viewModel.searchOpen.collectAsState()
    val sort by viewModel.sort.collectAsState()
    val ascending by viewModel.ascending.collectAsState()
    val filter by viewModel.filter.collectAsState()
    val transfers by viewModel.transfers.collectAsState()
    val uploadBatchSummary by manager.uploadBatchSummary.collectAsState()
    val syncing by viewModel.syncing.collectAsState()
    val preparingUploads by manager.preparingUploads.collectAsState()

    var menuOpen by remember { mutableStateOf(false) }
    var showNewSheet by remember { mutableStateOf(false) }
    var showTransfers by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<VaultEntry?>(null) }
    var moveTargets by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var trashTargets by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var menuEntry by remember { mutableStateOf<VaultEntry?>(null) }
    // Full-screen viewer over the pictures and videos of this view (snapshot taken on tap).
    var viewer by remember { mutableStateOf<Pair<List<VaultEntry.File>, String>?>(null) }
    var opening by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<VaultEntry.File?>(null) }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.holdLock(false)
        viewModel.upload(uris)
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        viewModel.holdLock(false)
        viewModel.upload(uris)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        viewModel.holdLock(false)
        val file = pendingExport
        pendingExport = null
        if (uri != null && file != null) {
            manager.exportFileToUri(file, uri)
        }
    }

    fun exportEntry(file: VaultEntry.File) {
        pendingExport = file
        viewModel.holdLock(true)
        exportLauncher.launch(file.name)
    }

    fun openEntry(entry: VaultEntry) {
        when (entry) {
            is VaultEntry.Folder -> viewModel.openFolder(entry.id)
            is VaultEntry.File -> if (entry.isImage || entry.isVideo) {
                val media = viewModel.visible.value.filterIsInstance<VaultEntry.File>().filter { it.isImage || it.isVideo }
                viewer = media.ifEmpty { listOf(entry) } to entry.id
            } else scope.launch {
                opening = true
                val file = manager.openFile(entry)
                opening = false
                if (file != null) {
                    when {
                        entry.isAudio -> onOpenVideo(file.absolutePath)
                        entry.isPdf -> onOpenPdf(file.absolutePath)
                        entry.isText -> onOpenText(file.absolutePath)
                        else -> FileSharingHelper.openFileExternally(context, file.absolutePath, entry.mime.ifBlank { "*/*" })
                    }
                }
            }
        }
    }

    val inSelection = selection.isNotEmpty()
    val onItemClick: (VaultEntry) -> Unit = { entry -> if (inSelection) viewModel.toggleSelect(entry.id) else openEntry(entry) }
    val onItemLongClick: (VaultEntry) -> Unit = { entry -> viewModel.toggleSelect(entry.id) }

    val folderName = (all.firstOrNull { it.id == folderId } as? VaultEntry.Folder)?.name
    val folders = items.filterIsInstance<VaultEntry.Folder>()
    val files = items.filterIsInstance<VaultEntry.File>()
    // Files on their way into this folder, shown like the others with their progress.
    val incoming = if (query.isBlank()) transfers.filter { it.isActive && it.folderId == folderId } else emptyList()

    Scaffold(
        topBar = {
            Column {
                when {
                    inSelection -> SelectionTopBar(
                        count = selection.size,
                        selected = viewModel.selectedEntries(),
                        onClose = viewModel::clearSelection,
                        onSelectAll = viewModel::selectAll,
                        onRename = { renameTarget = it },
                        onSave = { exportEntry(it); viewModel.clearSelection() },
                        onMove = { moveTargets = it },
                        onDelete = { trashTargets = it }
                    )
                    searchOpen -> SearchTopBar(
                        query = query,
                        onQuery = viewModel::setQuery,
                        onClose = { viewModel.setSearchOpen(false) }
                    )
                    else -> TopAppBar(
                        title = {
                            Text(
                                text = folderName ?: stringResource(R.string.vault_title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleLarge
                            )
                        },
                        navigationIcon = {
                            IconButton(onClick = { if (!viewModel.goUp()) onLeave() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vault_back))
                            }
                        },
                        actions = {
                            IconButton(onClick = { showNewFolder = true }) {
                                Icon(Icons.Default.CreateNewFolder, contentDescription = stringResource(R.string.create_folder))
                            }
                            IconButton(onClick = { viewModel.setSearchOpen(true) }) {
                                Icon(Icons.Default.Search, contentDescription = stringResource(R.string.vault_search))
                            }
                            IconButton(onClick = { viewModel.toggleGrid() }) {
                                Icon(if (grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView, contentDescription = null)
                            }
                            Box {
                                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, contentDescription = null) }
                                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.vault_uploads)) },
                                        leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
                                        onClick = { menuOpen = false; showTransfers = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.vault_trash)) },
                                        leadingIcon = { Icon(Icons.Default.Delete, null) },
                                        onClick = { menuOpen = false; viewModel.setShowTrash(true) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.vault_refresh)) },
                                        leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                        onClick = { menuOpen = false; viewModel.refresh() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.vault_settings)) },
                                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                                        onClick = { menuOpen = false; viewModel.setShowSettings(true) }
                                    )
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.vault_lock_now)) },
                                        leadingIcon = { Icon(Icons.Default.Lock, null) },
                                        onClick = { menuOpen = false; onLeave() }
                                    )
                                }
                            }
                        }
                    )
                }
                VaultPathChips(all = all, folderId = folderId, onOpen = viewModel::openFolder)
                FilterSortRow(
                    filterType = filter,
                    sortOrder = sort,
                    sortAscending = ascending,
                    onSetFilterType = viewModel::setFilter,
                    onSetSortOrder = viewModel::setSort,
                    onToggleSortDirection = viewModel::toggleAscending,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = !inSelection,
                enter = slideInVertically(initialOffsetY = { it * 2 }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it * 2 }) + fadeOut()
            ) {
                ExtendedFloatingActionButton(
                    onClick = { showNewSheet = true },
                    icon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(24.dp)) },
                    text = {
                        Text(
                            text = stringResource(R.string.new_label),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 6.dp, pressedElevation = 10.dp),
                    modifier = Modifier.padding(bottom = 8.dp, end = 4.dp)
                )
            }
        }
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = syncing,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier.padding(padding).fillMaxSize()
        ) {
            Column(Modifier.fillMaxSize()) {
                VaultTransferBanner(
                    summary = uploadBatchSummary,
                    transfers = transfers,
                    onOpen = { showTransfers = true },
                    onCancelAll = manager::cancelAllUploads
                )
                VaultMoveProgressBanner(
                    opsFlow = viewModel.activeVaultMoveOps,
                    onCancel = viewModel::cancelVaultMove
                )

                val animateItems = (folders.size + files.size + incoming.size) <= 100
                if (folders.isEmpty() && files.isEmpty() && incoming.isEmpty()) {
                    VaultEmptyState(searching = query.isNotBlank())
                } else if (grid) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (folders.isNotEmpty()) {
                            item(key = "header_folders", span = { GridItemSpan(maxLineSpan) }) {
                                GoogleDriveSectionHeader(
                                    title = stringResource(R.string.vault_folders_count, folders.size),
                                    sortOrder = sort,
                                    sortAscending = ascending,
                                    onToggleSortDirection = viewModel::toggleAscending
                                )
                            }
                            items(folders, key = { it.id }, contentType = { "vault_folder_grid" }) { folder ->
                                VaultFolderGridCard(
                                    folder = folder,
                                    stats = stats[folder.id],
                                    selected = folder.id in selection,
                                    onClick = { onItemClick(folder) },
                                    onLongClick = { onItemLongClick(folder) },
                                    onMore = { menuEntry = folder },
                                    modifier = if (animateItems) Modifier.animateItem() else Modifier
                                )
                            }
                        }
                        if (files.isNotEmpty() || incoming.isNotEmpty()) {
                            item(key = "header_files", span = { GridItemSpan(maxLineSpan) }) {
                                GoogleDriveSectionHeader(
                                    title = stringResource(R.string.vault_files_count, files.size),
                                    sortOrder = if (folders.isEmpty()) sort else null,
                                    sortAscending = ascending,
                                    onToggleSortDirection = viewModel::toggleAscending
                                )
                            }
                            items(incoming, key = { "up_" + it.id }, contentType = { "vault_incoming_grid" }) { t ->
                                VaultIncomingGridCard(t, onClick = { showTransfers = true }, modifier = if (animateItems) Modifier.animateItem() else Modifier)
                            }
                            items(files, key = { it.id }, contentType = { "vault_file_grid" }) { file ->
                                VaultFileGridCard(
                                    file = file,
                                    selected = file.id in selection,
                                    manager = manager,
                                    thumbCache = thumbCache,
                                    onClick = { onItemClick(file) },
                                    onLongClick = { onItemLongClick(file) },
                                    onMore = { menuEntry = file },
                                    modifier = if (animateItems) Modifier.animateItem() else Modifier
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(top = 4.dp, bottom = 88.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (folders.isNotEmpty()) {
                            item(key = "header_folders") {
                                GoogleDriveSectionHeader(
                                    title = stringResource(R.string.vault_folders_count, folders.size),
                                    sortOrder = sort,
                                    sortAscending = ascending,
                                    onToggleSortDirection = viewModel::toggleAscending,
                                    modifier = Modifier.padding(horizontal = 16.dp)
                                )
                            }
                            items(folders, key = { it.id }, contentType = { "vault_folder_list" }) { folder ->
                                VaultFolderListRow(
                                    folder = folder,
                                    stats = stats[folder.id],
                                    selected = folder.id in selection,
                                    onClick = { onItemClick(folder) },
                                    onLongClick = { onItemLongClick(folder) },
                                    onMore = { menuEntry = folder },
                                    modifier = if (animateItems) Modifier.animateItem() else Modifier
                                )
                            }
                        }
                        if (files.isNotEmpty() || incoming.isNotEmpty()) {
                            item(key = "header_files") {
                                GoogleDriveSectionHeader(
                                    title = stringResource(R.string.vault_files_count, files.size),
                                    sortOrder = if (folders.isEmpty()) sort else null,
                                    sortAscending = ascending,
                                    onToggleSortDirection = viewModel::toggleAscending,
                                    modifier = Modifier.padding(horizontal = 16.dp)
                                )
                            }
                            items(incoming, key = { "up_" + it.id }, contentType = { "vault_incoming_list" }) { t ->
                                VaultIncomingListRow(t, onClick = { showTransfers = true }, modifier = if (animateItems) Modifier.animateItem() else Modifier)
                            }
                            items(files, key = { it.id }, contentType = { "vault_file_list" }) { file ->
                                VaultFileListRow(
                                    file = file,
                                    selected = file.id in selection,
                                    manager = manager,
                                    thumbCache = thumbCache,
                                    onClick = { onItemClick(file) },
                                    onLongClick = { onItemLongClick(file) },
                                    onMore = { menuEntry = file },
                                    modifier = if (animateItems) Modifier.animateItem() else Modifier
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- sheets and dialogs ---------------------------------------------------------------------------------

    if (showNewSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showNewSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom = 28.dp, start = 20.dp, end = 20.dp)) {
                Text(
                    text = stringResource(R.string.create_new),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 16.dp, start = 4.dp)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    NewActionItem(Icons.Default.CreateNewFolder, stringResource(R.string.folder)) {
                        showNewSheet = false
                        showNewFolder = true
                    }
                    NewActionItem(Icons.Default.FileUpload, stringResource(R.string.upload)) {
                        showNewSheet = false
                        viewModel.holdLock(true)
                        pickFiles.launch(arrayOf("*/*"))
                    }
                    NewActionItem(Icons.Default.PermMedia, stringResource(R.string.vault_photos_videos)) {
                        showNewSheet = false
                        viewModel.holdLock(true)
                        try {
                            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                        } catch (_: Exception) {
                            pickFiles.launch(arrayOf("image/*", "video/*"))
                        }
                    }
                }
            }
        }
    }

    menuEntry?.let { entry ->
        VaultItemSheet(
            entry = entry,
            stats = (entry as? VaultEntry.Folder)?.let { stats[it.id] },
            trashMode = false,
            onDismiss = { menuEntry = null },
            onOpen = { openEntry(entry) },
            onSave = { (entry as? VaultEntry.File)?.let { exportEntry(it) } },
            onRename = { renameTarget = entry },
            onMove = { moveTargets = listOf(entry) },
            onDelete = { trashTargets = listOf(entry) },
            onRestore = {},
            onDeleteForever = {}
        )
    }

    if (showTransfers) {
        VaultTransfersSheet(
            transfers = transfers,
            onDismiss = { showTransfers = false },
            onCancel = manager::cancelTransfer,
            onRetry = manager::retryTransfer,
            onClear = manager::clearFinishedTransfers
        )
    }

    preparingUploads?.let { (prepared, total) ->
        AlertDialog(
            onDismissRequest = { manager.cancelPreparingUploads() },
            properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.preparing_file)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.upload_preparing_count, prepared, total))
                    if (prepared <= 0 || total <= 0) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = { (prepared.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { manager.cancelPreparingUploads() }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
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

    viewer?.let { (media, startId) ->
        VaultMediaViewer(
            files = media,
            startId = startId,
            manager = manager,
            thumbCache = thumbCache,
            onClose = { viewer = null }
        )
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

    trashTargets?.let { targets ->
        AlertDialog(
            onDismissRequest = { trashTargets = null },
            title = { Text(stringResource(R.string.vault_trash_confirm_title)) },
            text = { Text(stringResource(R.string.vault_trash_confirm_text, VaultPolicy.TRASH_DAYS)) },
            confirmButton = {
                TextButton(onClick = { trashTargets = null; viewModel.trash(targets) }) { Text(stringResource(R.string.vault_delete)) }
            },
            dismissButton = { TextButton(onClick = { trashTargets = null }) { Text(stringResource(R.string.vault_cancel)) } }
        )
    }

    moveTargets?.let { targets ->
        FolderPickerDialog(
            entries = all,
            moving = targets,
            onPick = { moveTargets = null; viewModel.move(targets, it) },
            onDismiss = { moveTargets = null }
        )
    }
}

// ---- top bars -----------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(
    count: Int,
    selected: List<VaultEntry>,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onRename: (VaultEntry) -> Unit,
    onSave: (VaultEntry.File) -> Unit,
    onMove: (List<VaultEntry>) -> Unit,
    onDelete: (List<VaultEntry>) -> Unit
) {
    TopAppBar(
        title = { Text(stringResource(R.string.vault_selected, count)) },
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.vault_cancel)) }
        },
        actions = {
            IconButton(onClick = onSelectAll) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.vault_select_all)) }
            if (selected.size == 1) {
                val only = selected.first()
                IconButton(onClick = { onRename(only) }) { Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.vault_rename)) }
                if (only is VaultEntry.File) {
                    IconButton(onClick = { onSave(only) }) { Icon(Icons.Default.Download, contentDescription = stringResource(R.string.vault_save_to_phone)) }
                }
            }
            IconButton(onClick = { onMove(selected) }) { Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = stringResource(R.string.vault_move)) }
            IconButton(onClick = { onDelete(selected) }) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.vault_delete)) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchTopBar(query: String, onQuery: (String) -> Unit, onClose: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { try { focus.requestFocus() } catch (_: Exception) {} }
    TopAppBar(
        title = {
            TextField(
                value = query,
                onValueChange = onQuery,
                placeholder = { Text(stringResource(R.string.vault_search)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vault_back)) }
        },
        actions = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.vault_clear)) }
            }
        }
    )
}

/** "🔒 Vault › Folder › Sub" chips, the same look as the Drive's path bar. */
@Composable
private fun VaultPathChips(all: List<VaultEntry>, folderId: String, onOpen: (String) -> Unit) {
    val path = remember(all, folderId) { VaultTree.path(all, folderId) }
    LazyRow(
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        item {
            val atRoot = path.isEmpty()
            Surface(
                color = if (atRoot) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !atRoot) { onOpen(VaultTree.ROOT) }
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                    Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.vault_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        items(path.size) { idx ->
            val crumb = path[idx]
            val isLast = idx == path.lastIndex
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("›", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                Surface(
                    color = if (isLast) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = !isLast) { onOpen(crumb.id) }
                ) {
                    Text(
                        text = crumb.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isLast) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun VaultEmptyState(searching: Boolean) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (searching) R.string.vault_no_results else R.string.vault_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// ---- uploads ------------------------------------------------------------------------------------------------

/** The bar at the top while files are being sent (same look as the Drive's transfer banner). */
@Composable
private fun VaultTransferBanner(
    summary: TransferBatchSummary?,
    transfers: List<VaultTransfer>,
    onOpen: () -> Unit,
    onCancelAll: () -> Unit
) {
    val context = LocalContext.current
    val failed = transfers.count { it.phase == TransferPhase.FAILED }
    var confirmCancelAll by remember { mutableStateOf(false) }

    LaunchedEffect(summary == null) {
        if (summary == null) confirmCancelAll = false
    }

    AnimatedVisibility(
        visible = summary != null || failed > 0,
        enter = fadeIn() + slideInVertically(),
        exit = fadeOut() + slideOutVertically()
    ) {
        Surface(
            color = if (summary == null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.88f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpen)
                .testTag("vault_upload_banner")
        ) {
            if (summary == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.vault_uploads_failed, failed),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            } else {
                val title = if (summary.totalCount == 1 && !summary.singleFileName.isNullOrBlank()) {
                    stringResource(R.string.transfer_banner_uploading_single, summary.singleFileName)
                } else {
                    stringResource(
                        R.string.transfer_banner_uploading_count,
                        summary.completedCount,
                        summary.totalCount
                    )
                }
                val tapHint = stringResource(R.string.transfer_banner_tap_hint)
                val subtitle = if (summary.totalBytes > 0L) {
                    val doneText = android.text.format.Formatter.formatShortFileSize(context, summary.transferredBytes)
                    val totalText = android.text.format.Formatter.formatShortFileSize(context, summary.totalBytes)
                    stringResource(R.string.transfer_banner_bytes_progress, doneText, totalText, summary.percentage, tapHint)
                } else {
                    stringResource(R.string.transfer_banner_pct_progress, summary.percentage, tapHint)
                }
                Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
                            )
                        }
                        IconButton(
                            onClick = { confirmCancelAll = true },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("vault_upload_cancel_all_button")
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.transfer_cancel_uploads_cd),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { summary.progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 8.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }
    }

    if (confirmCancelAll && summary != null) {
        AlertDialog(
            onDismissRequest = { confirmCancelAll = false },
            title = { Text(stringResource(R.string.cancel_vault_uploads_title)) },
            text = { Text(stringResource(R.string.cancel_vault_uploads_message, summary.activeCount)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmCancelAll = false
                        onCancelAll()
                    },
                    modifier = Modifier.testTag("confirm_cancel_vault_uploads_button")
                ) {
                    Text(
                        stringResource(R.string.cancel_all_uploads_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmCancelAll = false }) {
                    Text(stringResource(R.string.transfer_keep_running))
                }
            }
        )
    }
}

@Composable
private fun VaultMoveProgressBanner(
    opsFlow: kotlinx.coroutines.flow.StateFlow<List<com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress>>,
    onCancel: (String) -> Unit
) {
    val activeOps by opsFlow.collectAsState()
    var pendingCancelOp by remember { mutableStateOf<com.awd.teledrive.data.repository.TransferRepository.BackgroundOpProgress?>(null) }

    LaunchedEffect(activeOps) {
        val target = pendingCancelOp
        if (target != null && activeOps.none { it.opId == target.opId }) {
            pendingCancelOp = null
        }
    }

    AnimatedVisibility(
        visible = activeOps.isNotEmpty(),
        enter = fadeIn() + slideInVertically(),
        exit = fadeOut() + slideOutVertically()
    ) {
        Column(Modifier.fillMaxWidth()) {
            activeOps.forEach { op ->
                val pct = op.percentage
                val title = stringResource(R.string.bg_op_moving_banner_title, op.completed, op.total, pct)
                val subtitle = when {
                    op.waitingForNetwork -> stringResource(R.string.bg_op_waiting_network)
                    op.waitingFloodSec > 0 -> stringResource(
                        R.string.bg_op_waiting_flood_formatted,
                        com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(op.waitingFloodSec)
                    )
                    op.waitingCoolDownSec > 0 -> stringResource(
                        R.string.bg_op_cooling_down,
                        com.awd.teledrive.data.repository.TelegramSendGate.formatWaitCountdown(op.waitingCoolDownSec)
                    )
                    op.waitingTelegramPacing -> stringResource(R.string.bg_op_waiting_telegram)
                    else -> stringResource(R.string.bg_op_background_subtitle)
                }
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("vault_move_banner")
                ) {
                    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 10.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.DriveFileMove,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
                                )
                            }
                            IconButton(
                                onClick = { pendingCancelOp = op },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("vault_move_cancel_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.bg_op_cancel_cd),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { op.progressFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 8.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    }
                }
            }
        }
    }

    pendingCancelOp?.let { op ->
        val remaining = (op.total - op.completed).coerceAtLeast(1)
        AlertDialog(
            onDismissRequest = { pendingCancelOp = null },
            title = { Text(stringResource(R.string.cancel_bg_op_move_title)) },
            text = { Text(stringResource(R.string.cancel_bg_op_message, remaining)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = op.opId
                        pendingCancelOp = null
                        onCancel(id)
                    },
                    modifier = Modifier.testTag("confirm_cancel_vault_move_button")
                ) {
                    Text(
                        stringResource(R.string.cancel_bg_op_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCancelOp = null }) {
                    Text(stringResource(R.string.transfer_keep_running))
                }
            }
        )
    }
}

@Composable
private fun phaseLabel(t: VaultTransfer): String = when (t.phase) {
    TransferPhase.QUEUED -> stringResource(R.string.vault_phase_queued)
    TransferPhase.ENCRYPTING -> stringResource(R.string.vault_phase_encrypting)
    TransferPhase.UPLOADING -> stringResource(R.string.vault_phase_uploading)
    TransferPhase.DONE -> stringResource(R.string.vault_phase_done)
    TransferPhase.CANCELLED -> stringResource(R.string.vault_phase_cancelled)
    TransferPhase.FAILED -> t.error?.let { stringResource(noticeText(it)) } ?: stringResource(R.string.vault_phase_failed)
}

/** Every upload of this session: waiting, running, done, failed (with "try again"). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VaultTransfersSheet(
    transfers: List<VaultTransfer>,
    onDismiss: () -> Unit,
    onCancel: (String) -> Unit,
    onRetry: (String) -> Unit,
    onClear: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.vault_uploads), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    val done = transfers.count { it.phase == TransferPhase.DONE }
                    val waiting = transfers.count { it.isActive }
                    val failed = transfers.count { it.phase == TransferPhase.FAILED }
                    Text(
                        stringResource(R.string.vault_uploads_summary, done, waiting, failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onClear) { Text(stringResource(R.string.vault_clear)) }
            }
            Text(
                stringResource(R.string.vault_keep_open),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), modifier = Modifier.padding(vertical = 6.dp))
            if (transfers.isEmpty()) {
                Text(
                    stringResource(R.string.vault_no_uploads),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp)
                )
            } else {
                // Running first, then waiting, failed, and finished ones last.
                val ordered = transfers.sortedBy {
                    when (it.phase) {
                        TransferPhase.UPLOADING, TransferPhase.ENCRYPTING -> 0
                        TransferPhase.QUEUED -> 1
                        TransferPhase.FAILED -> 2
                        TransferPhase.CANCELLED -> 3
                        TransferPhase.DONE -> 4
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                    items(ordered, key = { it.id }) { t ->
                        val (icon, color) = iconAndColor(t.mime, t.name, folder = false)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
                        ) {
                            Surface(color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(10.dp), modifier = Modifier.size(40.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    when (t.phase) {
                                        TransferPhase.DONE -> Icon(Icons.Default.CheckCircle, null, tint = Color(0xFF2E7D32))
                                        TransferPhase.FAILED -> Icon(Icons.Default.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                                        else -> Icon(icon, null, tint = color)
                                    }
                                }
                            }
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                val pct = (t.progress * 100).toInt()
                                val line = buildString {
                                    append(phaseLabel(t))
                                    if (t.isActive && t.phase != TransferPhase.QUEUED) append(" • ").append(pct).append('%')
                                    if (t.totalBytes > 0) append(" • ").append(formatVaultSize(t.totalBytes))
                                }
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (t.phase == TransferPhase.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (t.isActive) {
                                    LinearProgressIndicator(
                                        progress = { t.progress },
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp).clip(RoundedCornerShape(2.dp))
                                    )
                                }
                            }
                            when {
                                t.isActive -> IconButton(onClick = { onCancel(t.id) }) {
                                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.vault_cancel))
                                }
                                t.phase == TransferPhase.FAILED || t.phase == TransferPhase.CANCELLED -> IconButton(onClick = { onRetry(t.id) }) {
                                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.vault_retry))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A file still on its way into this folder: shown in the grid with its progress. */
@Composable
private fun VaultIncomingGridCard(t: VaultTransfer, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val (icon, color) = iconAndColor(t.mime, t.name, folder = false)
    OutlinedCard(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().height(140.dp).background(color.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
                if (t.phase == TransferPhase.QUEUED) {
                    CircularProgressIndicator(modifier = Modifier.size(44.dp), strokeWidth = 3.dp, color = color.copy(alpha = 0.6f))
                } else {
                    CircularProgressIndicator(progress = { t.progress }, modifier = Modifier.size(52.dp), strokeWidth = 4.dp, color = color)
                    Text("${(t.progress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = color)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp)) {
                Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(phaseLabel(t), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun VaultIncomingListRow(t: VaultTransfer, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val (icon, color) = iconAndColor(t.mime, t.name, folder = false)
    ListItem(
        headlineContent = { Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                val pct = (t.progress * 100).toInt()
                Text(phaseLabel(t) + if (t.phase != TransferPhase.QUEUED) " • $pct%" else "", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp).clip(RoundedCornerShape(2.dp)))
            }
        },
        leadingContent = {
            Surface(color = color.copy(alpha = 0.1f), shape = RoundedCornerShape(10.dp), modifier = Modifier.size(48.dp)) {
                Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, tint = color) }
            }
        },
        modifier = modifier.clickable(onClick = onClick)
    )
}

// ---- folder and file cards (same design as the Drive's DriveGridItem / DriveListItem) -----------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VaultFolderGridCard(
    folder: VaultEntry.Folder,
    stats: VaultFolderStats?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .height(138.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Box(Modifier.fillMaxSize()) {
            Column(
                verticalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxSize().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Folder, contentDescription = null, tint = VaultFolderColor, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = folder.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onMore, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.MoreVert, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                }
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth().weight(1f).padding(end = 8.dp)) {
                    GoogleDriveFolderIcon(color = VaultFolderColor, isChannel = false, isSecure = false, modifier = Modifier.size(60.dp))
                }
                Text(
                    text = folderSubtitle(stats),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            if (selected) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp).size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VaultFileGridCard(
    file: VaultEntry.File,
    selected: Boolean,
    manager: VaultManager,
    thumbCache: SnapshotStateMap<String, ImageBitmap>,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (icon, color) = iconAndColor(file.mime, file.name, folder = false)
    val thumb = rememberVaultThumb(file, manager, thumbCache)
    OutlinedCard(
        modifier = modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f) else MaterialTheme.colorScheme.surface
        )
    ) {
        Box {
            Column(Modifier.fillMaxWidth()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxWidth().height(140.dp).background(color.copy(alpha = 0.08f))
                ) {
                    if (thumb != null) {
                        Image(bitmap = thumb, contentDescription = file.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        if (file.isVideo) PlayBadge(36)
                    } else {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(44.dp), tint = color)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp)
                ) {
                    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(file.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = onMore, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.MoreVert, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                }
            }
            if (selected) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VaultFolderListRow(
    folder: VaultEntry.Folder,
    stats: VaultFolderStats?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    trashNote: String? = null
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(42.dp)) {
            GoogleDriveFolderIcon(color = VaultFolderColor, isChannel = false, isSecure = false, modifier = Modifier.size(38.dp))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = folder.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = folderSubtitle(stats) + (trashNote ?: dateSuffix(folder.created)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(4.dp))
        }
        IconButton(onClick = onMore) {
            Icon(Icons.Default.MoreVert, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VaultFileListRow(
    file: VaultEntry.File,
    selected: Boolean,
    manager: VaultManager,
    thumbCache: SnapshotStateMap<String, ImageBitmap>,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    trashNote: String? = null
) {
    val (icon, color) = iconAndColor(file.mime, file.name, folder = false)
    val thumb = rememberVaultThumb(file, manager, thumbCache)
    ListItem(
        headlineContent = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(formatVaultSize(file.size) + (trashNote ?: dateSuffix(file.created)), style = MaterialTheme.typography.bodySmall) },
        leadingContent = {
            Surface(color = color.copy(alpha = 0.1f), shape = RoundedCornerShape(10.dp), modifier = Modifier.size(48.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    if (thumb != null) {
                        Image(bitmap = thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        if (file.isVideo) PlayBadge(20)
                    } else {
                        Icon(icon, contentDescription = null, tint = color)
                    }
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                }
                IconButton(onClick = onMore) { Icon(Icons.Default.MoreVert, contentDescription = null) }
            }
        },
        modifier = modifier
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f) else MaterialTheme.colorScheme.surface)
    )
}

@Composable
private fun PlayBadge(size: Int) {
    Box(
        modifier = Modifier.size(size.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size((size * 0.58f).dp))
    }
}

/** The bottom sheet behind a card's ⋮ button (same look as the Drive's item sheet). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultItemSheet(
    entry: VaultEntry,
    stats: VaultFolderStats?,
    trashMode: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
    onDeleteForever: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
                if (entry is VaultEntry.Folder) {
                    GoogleDriveFolderIcon(color = VaultFolderColor, isChannel = false, isSecure = false, modifier = Modifier.size(38.dp))
                } else {
                    val file = entry as VaultEntry.File
                    val (icon, color) = iconAndColor(file.mime, file.name, folder = false)
                    Surface(color = color.copy(alpha = 0.14f), shape = RoundedCornerShape(10.dp), modifier = Modifier.size(40.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp)) }
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val subtitle = when (entry) {
                        is VaultEntry.Folder -> folderSubtitle(stats)
                        is VaultEntry.File -> formatVaultSize(entry.size) + dateSuffix(entry.created)
                    }
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), modifier = Modifier.padding(vertical = 6.dp))
            if (trashMode) {
                SheetRow(Icons.Default.RestoreFromTrash, stringResource(R.string.vault_restore), MaterialTheme.colorScheme.primary) { onRestore(); onDismiss() }
                SheetRow(Icons.Default.DeleteForever, stringResource(R.string.vault_delete_forever), MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.error) { onDeleteForever(); onDismiss() }
            } else {
                SheetRow(Icons.AutoMirrored.Filled.OpenInNew, stringResource(R.string.vault_open)) { onDismiss(); onOpen() }
                if (entry is VaultEntry.File) {
                    SheetRow(Icons.Default.Download, stringResource(R.string.vault_save_to_phone)) { onDismiss(); onSave() }
                }
                SheetRow(Icons.Default.Edit, stringResource(R.string.vault_rename)) { onDismiss(); onRename() }
                SheetRow(Icons.AutoMirrored.Filled.DriveFileMove, stringResource(R.string.vault_move)) { onDismiss(); onMove() }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), modifier = Modifier.padding(vertical = 6.dp))
                SheetRow(Icons.Default.Delete, stringResource(R.string.vault_move_to_trash), MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.error) { onDismiss(); onDelete() }
            }
        }
    }
}

@Composable
private fun SheetRow(
    icon: ImageVector,
    label: String,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 13.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(18.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = textColor)
    }
}

// ---- dialogs ------------------------------------------------------------------------------------------------

@Composable
private fun NameDialog(title: String, initial: String, confirmLabel: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { try { focus.requestFocus() } catch (_: Exception) {} }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(120) },
                singleLine = true,
                label = { Text(stringResource(R.string.vault_name)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) onConfirm(text) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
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
        .map { it to VaultTree.path(entries, it.id) }
        .sortedBy { (_, path) -> path.joinToString("/") { p -> p.name.lowercase() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_move_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FolderPickRow(name = stringResource(R.string.vault_top_level), depth = 0, icon = Icons.Default.Lock) { onPick(VaultTree.ROOT) }
                folders.forEach { (folder, path) ->
                    FolderPickRow(name = folder.name, depth = path.size) { onPick(folder.id) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } }
    )
}

@Composable
private fun FolderPickRow(name: String, depth: Int, icon: ImageVector = Icons.Default.Folder, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 10.dp)
    ) {
        Spacer(Modifier.width((depth * 14).dp))
        Icon(icon, contentDescription = null, tint = VaultFolderColor, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
    }
}

// ---- helpers ------------------------------------------------------------------------------------------------

private const val THUMB_CACHE_MAX = 60

/** Decrypted preview of a picture or video, cached in memory while the Vault is open. */
@Composable
internal fun rememberVaultThumb(file: VaultEntry.File, manager: VaultManager, cache: SnapshotStateMap<String, ImageBitmap>): ImageBitmap? {
    if (!file.isImage && !file.isVideo) return null
    val cached = cache[file.id]
    if (cached != null) return cached
    val loaded by produceState<ImageBitmap?>(initialValue = null, file.id) {
        suspend fun decode(bytes: ByteArray?): ImageBitmap? = if (bytes == null) null else withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
        // The stored preview shows at once; an older small one is then replaced by a sharp one.
        val stored = manager.storedThumbnail(file)
        if (stored != null) value = decode(stored.first)
        if (stored == null || !stored.second) {
            decode(manager.thumbnail(file, sharpen = true))?.let { value = it }
        }
        value?.let {
            // Sharp previews are bigger: keep memory bounded in a long Vault.
            if (cache.size >= THUMB_CACHE_MAX) cache.clear()
            cache[file.id] = it
        }
    }
    return loaded
}

@Composable
private fun folderSubtitle(stats: VaultFolderStats?): String =
    stringResource(R.string.vault_files_size, stats?.files ?: 0, formatVaultSize(stats?.bytes ?: 0L))

private fun dateSuffix(createdSec: Long): String =
    if (createdSec > 0) " • " + SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date(createdSec * 1000L)) else ""

internal fun formatVaultSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val group = (log10(size.toDouble()) / log10(1000.0)).toInt().coerceIn(0, units.lastIndex)
    return String.format(Locale.getDefault(), "%.1f %s", size / 1000.0.pow(group.toDouble()), units[group])
}

/** Icon and color by file type, the same choice as the Drive. */
@Composable
internal fun iconAndColor(mime: String, name: String, folder: Boolean): Pair<ImageVector, Color> = when {
    folder -> Icons.Default.Folder to VaultFolderColor
    mime.startsWith("image/") -> Icons.Default.Image to Color(0xFF4CAF50)
    mime.startsWith("video/") -> Icons.Default.VideoFile to Color(0xFFE91E63)
    mime.startsWith("audio/") -> Icons.Default.AudioFile to Color(0xFFFF9800)
    mime == "application/pdf" -> Icons.Default.PictureAsPdf to Color(0xFFF44336)
    mime.contains("zip") || mime.contains("rar") || mime.contains("7z") -> Icons.Default.FolderZip to Color(0xFF9C27B0)
    mime.contains("text/") -> Icons.AutoMirrored.Filled.Article to Color(0xFF607D8B)
    mime.equals("application/vnd.android.package-archive", ignoreCase = true) || name.endsWith(".apk", ignoreCase = true) ->
        Icons.Default.Android to Color(0xFF3DDC84)
    else -> Icons.AutoMirrored.Filled.InsertDriveFile to MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun entryIcon(entry: VaultEntry): ImageVector = when (entry) {
    is VaultEntry.Folder -> Icons.Default.Folder
    is VaultEntry.File -> iconAndColor(entry.mime, entry.name, folder = false).first
}
