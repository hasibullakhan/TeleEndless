package com.awd.teledrive.ui.screens.gallery

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.CircleShape
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.ui.draw.scale
import androidx.compose.animation.core.animateFloatAsState
import com.awd.teledrive.ui.screens.home.MoveCopyFolderDialog
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.ui.graphics.asImageBitmap
import com.awd.teledrive.gallery.CaptureTime
import com.awd.teledrive.gallery.GalleryPhase
import com.awd.teledrive.gallery.GalleryStopReason
import com.awd.teledrive.gallery.data.GalleryStatus
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.awd.teledrive.R
import com.awd.teledrive.gallery.CaptureTimeParser
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.MediaAccess
import com.awd.teledrive.gallery.data.GalleryGridRow
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    onOpenItem: (String) -> Unit,
    onOpenBackupSettings: () -> Unit,
    onFirstVisitSetup: () -> Unit,
    onOpenTrash: () -> Unit,
    viewModel: GalleryViewModel = hiltViewModel()
) {
    val sections by viewModel.sections.collectAsState()
    val itemCount by viewModel.itemCount.collectAsState()
    val header by viewModel.header.collectAsState()
    val restore by viewModel.restore.collectAsState()
    var columns by rememberSaveable { mutableIntStateOf(4) }
    var splitItem by remember { mutableStateOf<GalleryGridRow?>(null) }
    val selected by viewModel.selected.collectAsState()
    val batch by viewModel.batch.collectAsState()
    val driveFolders by viewModel.driveFolders.collectAsState()
    val trashCount by viewModel.trashCount.collectAsState()
    val favoriteShas by viewModel.favoriteShas.collectAsState()
    val favoritesOnly by viewModel.favoritesOnly.collectAsState()
    val selectionMode = selected.isNotEmpty()
    var confirmDelete by remember { mutableStateOf<List<GalleryItemUi>?>(null) }
    var copyItems by remember { mutableStateOf<List<GalleryItemUi>?>(null) }
    val context = LocalContext.current

    BackHandler(enabled = selectionMode) { viewModel.clearSelection() }
    BackHandler(enabled = favoritesOnly && !selectionMode) { viewModel.setFavoritesOnly(false) }
    LaunchedEffect(Unit) {
        viewModel.favoriteEvents.collect { (made, n) ->
            val text = when {
                n == 0 -> context.getString(R.string.gallery_favorite_failed)
                made -> context.resources.getQuantityString(R.plurals.gallery_favorited_n, n, n)
                else -> context.resources.getQuantityString(R.plurals.gallery_unfavorited_n, n, n)
            }
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // First visit of an account that was never set up: show where Gallery backup is set up, once.
    LaunchedEffect(Unit) {
        if (viewModel.consumeFirstVisitRedirect()) onFirstVisitSetup()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onScreenShown() }

    splitItem?.let { item ->
        AlertDialog(
            onDismissRequest = { splitItem = null },
            title = { Text(item.displayName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { Text(stringResource(R.string.gallery_split_message, item.partCount)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.restoreToPhone(item)
                    splitItem = null
                }) { Text(stringResource(R.string.gallery_restore_to_phone)) }
            },
            dismissButton = { TextButton(onClick = { splitItem = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    RestoreDialog(restore, onDismiss = viewModel::dismissRestore)
    BatchDialog(batch, onDismiss = viewModel::dismissBatch)
    confirmDelete?.let { list ->
        val cloud = list.count { it is GalleryItemUi.Cloud }
        // Checked live: items whose only copy is in the cloud are gone for good once the trash is emptied.
        val cloudOnly by produceState<Int?>(initialValue = null, list) { value = viewModel.countWithoutPhoneCopy(list) }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            icon = { Icon(Icons.Default.DeleteOutline, null) },
            title = { Text(pluralStringResource(R.plurals.gallery_delete_title, list.size, list.size)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        stringResource(R.string.gallery_delete_message) +
                            if (cloud < list.size) "\n\n" + stringResource(R.string.gallery_delete_local_skipped, list.size - cloud) else ""
                    )
                    if ((cloudOnly ?: 0) > 0) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            stringResource(R.string.gallery_delete_cloud_only_warning, cloudOnly ?: 0),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = list.isNotEmpty() && cloudOnly != null,
                    onClick = {
                        viewModel.deleteSelected(list)
                        confirmDelete = null
                    }
                ) { Text(stringResource(R.string.gallery_delete_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    copyItems?.let { list ->
        MoveCopyFolderDialog(
            isCopy = true,
            folders = driveFolders,
            currentFolderId = null,
            currentVirtualFolderId = "",
            itemCount = list.size,
            onDismiss = { copyItems = null },
            onCreateNewFolder = { name, isVirtual, parentVfId, onResult -> viewModel.createDriveFolder(name, isVirtual, parentVfId, onResult) },
            onSelectDestination = { destination ->
                viewModel.copySelectedToDrive(list, destination)
                copyItems = null
            }
        )
    }

    Scaffold(
        topBar = {
            if (selectionMode) {
                val chosen = viewModel.selectedItems()
                // All chosen items are favourites already: the star takes them out again.
                val allFavorite = chosen.isNotEmpty() && chosen.all { item ->
                    GalleryViewModel.shaOf(item)?.lowercase()?.let { it in favoriteShas } == true
                }
                SelectionTopBar(
                    count = selected.size,
                    allFavorite = allFavorite,
                    onFavorite = { viewModel.setFavorite(viewModel.selectedItems(), !allFavorite) },
                    onClose = viewModel::clearSelection,
                    onSelectAll = viewModel::selectAll,
                    onDelete = { confirmDelete = viewModel.selectedItems() },
                    onCopy = { copyItems = viewModel.selectedItems() },
                    onSave = { viewModel.saveSelectedToPhone(viewModel.selectedItems()) }
                )
            } else CenterAlignedTopAppBar(
                navigationIcon = {
                    if (favoritesOnly) {
                        IconButton(onClick = { viewModel.setFavoritesOnly(false) }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.gallery_show_all))
                        }
                    }
                },
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(if (favoritesOnly) R.string.gallery_favorites else R.string.gallery), fontWeight = FontWeight.SemiBold)
                        if (itemCount > 0) {
                            Text(
                                pluralStringResource(R.plurals.gallery_item_count, itemCount, itemCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.setFavoritesOnly(!favoritesOnly) }) {
                        Icon(
                            if (favoritesOnly) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = stringResource(if (favoritesOnly) R.string.gallery_show_all else R.string.gallery_show_favorites),
                            tint = if (favoritesOnly) Color(0xFFFFC107) else LocalContentColor.current
                        )
                    }
                    if (itemCount > 0) {
                        IconButton(onClick = { columns = when (columns) { 3 -> 4; 4 -> 5; else -> 3 } }) {
                            Icon(
                                if (columns >= 4) Icons.Default.GridView else Icons.Default.GridOn,
                                contentDescription = stringResource(R.string.gallery_change_grid)
                            )
                        }
                    }
                    if (trashCount > 0) {
                        IconButton(onClick = onOpenTrash) {
                            BadgedBox(badge = { Badge { Text(if (trashCount > 99) "99+" else trashCount.toString()) } }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.gallery_trash_open))
                            }
                        }
                    }
                    IconButton(onClick = onOpenBackupSettings) {
                        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.gallery_backup_settings))
                    }
                },
                modifier = Modifier.statusBarsPadding(),
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            contentPadding = PaddingValues(start = 6.dp, top = 4.dp, end = 6.dp, bottom = padding.calculateBottomPadding() + 24.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            if (!favoritesOnly) item(key = "status", span = { GridItemSpan(maxLineSpan) }, contentType = "status") {
                GalleryStatusCard(
                    header = header,
                    hasItems = itemCount > 0,
                    onOpenBackupSettings = onOpenBackupSettings,
                    onResume = viewModel::resume,
                    onRetry = viewModel::retryFailed,
                    onBackUpNow = viewModel::backUpNow
                )
            }
            if (favoritesOnly && itemCount == 0) {
                item(key = "empty_fav", span = { GridItemSpan(maxLineSpan) }, contentType = "empty") {
                    EmptyFavorites()
                }
            } else if (itemCount == 0 && header.overall != GalleryPolicy.Overall.NOT_SET_UP) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }, contentType = "empty") {
                    EmptyGallery(header.overall)
                }
            }
            sections.forEach { section ->
                item(key = "h_${section.key}", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                    SectionHeader(section.day, section.items.size)
                }
                items(items = section.items, key = { it.key }, contentType = { "tile" }) { item ->
                    GalleryTile(
                        item = item,
                        loadThumbnail = viewModel::thumbnailPath,
                        resolveFileId = viewModel::currentFileId,
                        selectionMode = selectionMode,
                        isSelected = item.key in selected,
                        isFavorite = GalleryViewModel.shaOf(item)?.lowercase()?.let { it in favoriteShas } == true,
                        onClick = {
                            if (selectionMode) {
                                viewModel.toggleSelected(item.key)
                            } else {
                                // Our own viewer, over exactly this grid: the tapped tile is what opens,
                                // and items on this phone are shown from the phone (no download).
                                viewModel.prepareViewer()
                                onOpenItem(item.key)
                            }
                        },
                        onLongClick = { viewModel.toggleSelected(item.key) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(day: CaptureTimeParser.Day?, count: Int) {
    val title = dayTitle(day)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 14.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) { heading() }
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f), shape = RoundedCornerShape(50)) {
                Text(
                    "$count",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
        if (day == null) {
            Text(
                stringResource(R.string.gallery_date_unknown_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** "Today", "Yesterday", "Sat, 15 Jun" (this year) or "Sat, 15 Jun 2024", in the phone's language. */
@Composable
private fun dayTitle(day: CaptureTimeParser.Day?): String {
    if (day == null) return stringResource(R.string.gallery_date_unknown)
    val today = remember { CaptureTimeParser.dayIn(System.currentTimeMillis(), TimeZone.getDefault()) }
    val yesterday = remember { CaptureTimeParser.dayIn(System.currentTimeMillis() - 86_400_000L, TimeZone.getDefault()) }
    return when (day) {
        today -> stringResource(R.string.gallery_today)
        yesterday -> stringResource(R.string.gallery_yesterday)
        else -> {
            val locale = Locale.getDefault()
            remember(day, locale) {
                val skeleton = if (day.year == today.year) "EEEdMMM" else "EEEdMMMyyyy"
                val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
                val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), locale).apply {
                    clear()
                    set(day.year, day.month - 1, day.dayOfMonth, 12, 0)
                }
                java.text.SimpleDateFormat(pattern, locale).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(cal.time)
            }
        }
    }
}

/** Opens a phone photo/video that is not backed up yet in the phone's own viewer. */
private fun openOnPhone(context: Context, uri: Uri, mime: String?, isVideo: Boolean) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime ?: if (isVideo) "video/*" else "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GalleryTile(
    item: GalleryItemUi,
    loadThumbnail: suspend (GalleryGridRow) -> String?,
    /** This app run's Telegram file id of a cloud item (stored ids may mean another file). */
    resolveFileId: suspend (GalleryGridRow) -> Int?,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** Small text on the tile's top edge (the trash shows the days left). */
    footer: String? = null,
    showLocalBadge: Boolean = true,
    isFavorite: Boolean = false
) {
    val label = stringResource(if (item.isVideo) R.string.gallery_video_label else R.string.gallery_photo_label, item.displayName)
    val scale by animateFloatAsState(if (isSelected) 0.86f else 1f, label = "tileScale")
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .scale(scale)
            .clip(RoundedCornerShape(if (isSelected) 10.dp else 4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(
                onClickLabel = stringResource(R.string.gallery_open),
                role = Role.Image,
                onLongClickLabel = stringResource(R.string.gallery_select),
                onLongClick = onLongClick,
                onClick = onClick
            )
    ) {
        when (item) {
            is GalleryItemUi.Cloud -> CloudThumb(item, label, loadThumbnail, resolveFileId)
            is GalleryItemUi.Local -> PhoneThumb(item.uri, item.isVideo, label, onFailed = {})
        }
        val split = (item as? GalleryItemUi.Cloud)?.row?.partCount?.let { it > 1 } == true
        if (item.isVideo || split) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (item.isVideo) Icon(Icons.Default.PlayCircle, null, tint = Color.White.copy(alpha = 0.92f), modifier = Modifier.size(18.dp))
                if (split) {
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Default.Layers, null, tint = Color.White.copy(alpha = 0.92f), modifier = Modifier.size(16.dp))
                }
            }
        }
        if (item is GalleryItemUi.Local && showLocalBadge) LocalBadge(item.row.status, Modifier.align(Alignment.TopEnd))
        if (isFavorite) {
            Icon(
                Icons.Default.Star,
                contentDescription = stringResource(R.string.gallery_favorites),
                tint = Color(0xFFFFC107),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .background(Color.Black.copy(alpha = 0.35f), CircleShape)
                    .padding(2.dp)
                    .size(14.dp)
            )
        }
        if (footer != null) {
            Text(
                footer,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            )
        }
        if (selectionMode) {
            if (isSelected) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)))
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .size(22.dp)
                    .background(if (isSelected) Color.White else Color.Black.copy(alpha = 0.25f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(
    count: Int,
    allFavorite: Boolean,
    onFavorite: () -> Unit,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onDelete: () -> Unit,
    onCopy: () -> Unit,
    onSave: () -> Unit
) {
    androidx.compose.material3.TopAppBar(
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel)) }
        },
        title = { Text(pluralStringResource(R.plurals.gallery_selected_count, count, count), fontWeight = FontWeight.SemiBold) },
        actions = {
            IconButton(onClick = onSelectAll) { Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.gallery_select_all)) }
            IconButton(onClick = onFavorite) {
                Icon(
                    if (allFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = stringResource(if (allFavorite) R.string.gallery_favorite_remove else R.string.gallery_favorite_add),
                    tint = if (allFavorite) Color(0xFFFFC107) else LocalContentColor.current
                )
            }
            IconButton(onClick = onSave) { Icon(Icons.Default.FileDownload, contentDescription = stringResource(R.string.gallery_save_to_phone)) }
            IconButton(onClick = onCopy) { Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = stringResource(R.string.gallery_copy_to_drive)) }
            IconButton(onClick = onDelete) { Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.gallery_delete_from_cloud)) }
        },
        modifier = Modifier.statusBarsPadding(),
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    )
}

/** Progress and result of a batch action (delete, copy to Drive, save to phone). */
@Composable
private fun BatchDialog(batch: GalleryViewModel.BatchUi, onDismiss: () -> Unit) {
    when (batch) {
        GalleryViewModel.BatchUi.Idle -> Unit
        is GalleryViewModel.BatchUi.Running -> AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    stringResource(
                        when (batch.kind) {
                            GalleryViewModel.BatchKind.DELETE -> R.string.gallery_batch_deleting
                            GalleryViewModel.BatchKind.COPY -> R.string.gallery_batch_copying
                            GalleryViewModel.BatchKind.SAVE -> R.string.gallery_batch_saving
                        }
                    )
                )
            },
            text = {
                Column {
                    Text("${batch.done} / ${batch.total}")
                    Spacer(Modifier.height(10.dp))
                    if (batch.total > 0) {
                        LinearProgressIndicator(progress = { batch.done.toFloat() / batch.total }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {}
        )
        is GalleryViewModel.BatchUi.Done -> AlertDialog(
            onDismissRequest = onDismiss,
            icon = { Icon(if (batch.ok > 0) Icons.Default.CheckCircle else Icons.Default.ErrorOutline, null) },
            title = {
                Text(
                    when (batch.kind) {
                        GalleryViewModel.BatchKind.DELETE -> pluralStringResource(R.plurals.gallery_batch_deleted, batch.ok, batch.ok)
                        GalleryViewModel.BatchKind.COPY -> pluralStringResource(R.plurals.gallery_batch_copied, batch.ok, batch.ok)
                        GalleryViewModel.BatchKind.SAVE -> pluralStringResource(R.plurals.gallery_batch_saved, batch.ok, batch.ok)
                    }
                )
            },
            text = {
                val lines = buildList {
                    if (batch.kind == GalleryViewModel.BatchKind.SAVE && batch.ok > 0) add(stringResource(R.string.gallery_batch_saved_where))
                    if (batch.kind == GalleryViewModel.BatchKind.COPY && batch.ok > 0) add(stringResource(R.string.gallery_batch_copied_note))
                    if (batch.noSpaceNeeded != null && batch.noSpaceFree != null) {
                        add(
                            stringResource(
                                R.string.not_enough_space,
                                com.awd.teledrive.core.utils.FileUtils.formatSize(batch.noSpaceNeeded),
                                com.awd.teledrive.core.utils.FileUtils.formatSize(batch.noSpaceFree)
                            )
                        )
                    } else if (batch.skipped > 0) {
                        add(
                            stringResource(
                                when (batch.kind) {
                                    GalleryViewModel.BatchKind.DELETE -> R.string.gallery_batch_skipped_delete
                                    GalleryViewModel.BatchKind.COPY -> R.string.gallery_batch_skipped_copy
                                    GalleryViewModel.BatchKind.SAVE -> R.string.gallery_batch_skipped_save
                                },
                                batch.skipped
                            )
                        )
                    }
                }
                if (lines.isNotEmpty()) Text(lines.joinToString("\n\n"))
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
        )
    }
}

/** Small corner badge on phone items that are not in the cloud yet. */
@Composable
private fun LocalBadge(status: String, modifier: Modifier) {
    val (icon, tint) = when (status) {
        GalleryStatus.UPLOADING -> Icons.Default.CloudUpload to Color.White
        GalleryStatus.FAILED, GalleryStatus.BLOCKED_ORIGINAL -> Icons.Default.ErrorOutline to Color(0xFFFFB4AB)
        else -> Icons.Default.CloudOff to Color.White
    }
    Box(
        modifier = modifier
            .padding(4.dp)
            .size(20.dp)
            .background(Color.Black.copy(alpha = 0.45f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
    }
}

/** Cloud item: the sharp copy on this phone when there is one, else Telegram's small preview. */
@Composable
private fun BoxScope.CloudThumb(
    item: GalleryItemUi.Cloud,
    label: String,
    loadThumbnail: suspend (GalleryGridRow) -> String?,
    resolveFileId: suspend (GalleryGridRow) -> Int?
) {
    var useLocal by remember(item.key) { mutableStateOf(item.localUri != null) }
    val local = item.localUri
    if (useLocal && local != null) {
        PhoneThumb(local, item.isVideo, label, onFailed = { useLocal = false })
        return
    }
    val row = item.row
    val context = LocalContext.current
    val path by produceState<String?>(initialValue = row.thumbnailPath?.takeIf { File(it).exists() }, row.thumbnailFileId, row.thumbnailPath) {
        if (value == null) value = loadThumbnail(row)
    }
    val p = path
    // Read from the message in this app run: a file id stored earlier may now mean another file.
    val fileId by produceState<Int?>(initialValue = null, row.chatId, row.messageId) { value = resolveFileId(row) }
    val freshId = fileId
    // A photo or video that is not on this phone: Telegram keeps only a small (blurry) preview, so a
    // sharp copy is made while it is on screen (same as Drive, see SharpPreviewManager; videos need
    // only the few MB that hold their first picture).
    val sharpFile = remember(row.chatId, row.messageId, p, row.localPath, freshId) {
        if (row.partCount > 1 || row.remoteUniqueId.isNullOrBlank() || freshId == null) null
        else com.awd.teledrive.domain.model.DriveItem.File(
            id = row.messageId,
            parentChatId = row.chatId,
            name = row.displayName,
            size = row.byteLength,
            mimeType = row.mimeType,
            telegramFileId = freshId,
            thumbnailPath = p,
            localPath = row.localPath?.takeIf { File(it).exists() },
            remoteUniqueId = row.remoteUniqueId
        )
    }
    val sharpRequest = sharpFile?.let { com.awd.teledrive.ui.screens.common.rememberThumbnailRequest(it, "gallery") }
    if (sharpRequest != null) {
        AsyncImage(model = sharpRequest, contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    } else if (p != null) {
        val request = remember(p) {
            ImageRequest.Builder(context).data(File(p)).memoryCacheKey("gallery_$p").crossfade(true).build()
        }
        AsyncImage(model = request, contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    } else {
        PlaceholderIcon(item.isVideo, label)
    }
}

/** A photo/video on this phone: the system thumbnail (Android 10+) or a decoded preview. */
@Composable
private fun BoxScope.PhoneThumb(uri: Uri, isVideo: Boolean, label: String, onFailed: () -> Unit) {
    val context = LocalContext.current
    if (PhoneThumbnails.isSupported) {
        val bitmap by produceState(initialValue = PhoneThumbnails.cached(uri), uri) {
            if (value == null) {
                value = PhoneThumbnails.load(context, uri, isVideo)
                if (value == null) onFailed()
            }
        }
        val b = bitmap
        if (b != null) {
            val image = remember(b) { b.asImageBitmap() }
            Image(bitmap = image, contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            PlaceholderIcon(isVideo, label)
        }
    } else {
        val request = remember(uri) {
            ImageRequest.Builder(context).data(uri).memoryCacheKey("phone_$uri").crossfade(true).build()
        }
        AsyncImage(
            model = request,
            contentDescription = label,
            contentScale = ContentScale.Crop,
            onError = { onFailed() },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun BoxScope.PlaceholderIcon(isVideo: Boolean, label: String) {
    Icon(
        if (isVideo) Icons.Default.PlayCircle else Icons.Default.Image,
        contentDescription = label,
        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier
            .align(Alignment.Center)
            .size(28.dp)
    )
}

@Composable
private fun GalleryStatusCard(
    header: GalleryHeaderState,
    hasItems: Boolean,
    onOpenBackupSettings: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onBackUpNow: () -> Unit
) {
    val waiting = header.counts.waiting
    when (header.overall) {
        GalleryPolicy.Overall.NOT_SET_UP -> StatusCard(
            icon = Icons.Default.PhotoLibrary,
            title = stringResource(R.string.gallery_setup_title),
            text = stringResource(R.string.gallery_setup_text),
            action = stringResource(R.string.gallery_setup_button),
            onAction = onOpenBackupSettings,
            prominent = true
        )
        GalleryPolicy.Overall.PAUSED -> StatusCard(
            icon = Icons.Default.PauseCircle,
            title = stringResource(R.string.gallery_status_paused),
            text = stringResource(R.string.gallery_status_paused_text),
            action = stringResource(R.string.gallery_resume),
            onAction = onResume
        )
        GalleryPolicy.Overall.NO_PERMISSION -> StatusCard(
            icon = Icons.Default.Lock,
            title = stringResource(R.string.gallery_status_no_permission),
            text = stringResource(R.string.gallery_status_no_permission_text),
            action = stringResource(R.string.gallery_manage_access),
            onAction = onOpenBackupSettings,
            warning = true
        )
        GalleryPolicy.Overall.ORIGINAL_ACCESS_NEEDED -> StatusCard(
            icon = Icons.Default.LocationOff,
            title = stringResource(R.string.gallery_status_original_access),
            text = stringResource(R.string.gallery_status_original_access_text),
            action = stringResource(R.string.gallery_manage_access),
            onAction = onOpenBackupSettings,
            warning = true
        )
        GalleryPolicy.Overall.NO_FOLDERS -> StatusCard(
            icon = Icons.Default.FolderOff,
            title = stringResource(R.string.gallery_status_no_folders),
            text = stringResource(R.string.gallery_status_no_folders_text),
            action = stringResource(R.string.gallery_choose_folders),
            onAction = onOpenBackupSettings,
            warning = true
        )
        GalleryPolicy.Overall.SIGNED_OUT -> StatusCard(
            icon = Icons.Default.CloudOff,
            title = stringResource(R.string.gallery_status_signed_out),
            text = stringResource(R.string.gallery_status_signed_out_text),
            warning = true
        )
        GalleryPolicy.Overall.WAITING_FOR_WIFI -> StatusCard(
            icon = Icons.Default.WifiOff,
            title = stringResource(R.string.gallery_status_waiting_wifi),
            text = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting) + " · " + stringResource(R.string.gallery_status_waiting_wifi_text)
        )
        GalleryPolicy.Overall.WAITING_FOR_MOBILE -> StatusCard(
            icon = Icons.Default.SignalCellularAlt,
            title = stringResource(R.string.gallery_status_waiting_mobile),
            text = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting) + " · " + stringResource(R.string.gallery_status_waiting_mobile_text)
        )
        GalleryPolicy.Overall.WAITING_FOR_CHARGING -> StatusCard(
            icon = Icons.Default.BatteryChargingFull,
            title = stringResource(R.string.gallery_status_waiting_charging),
            text = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting) + " · " + stringResource(R.string.gallery_status_waiting_charging_text)
        )
        GalleryPolicy.Overall.OFFLINE -> StatusCard(
            icon = Icons.Default.CloudOff,
            title = stringResource(R.string.gallery_status_offline),
            text = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting)
        )
        GalleryPolicy.Overall.BACKING_UP -> {
            val done = header.counts.done
            val total = done + waiting
            val line = when {
                header.currentName != null -> listOfNotNull(
                    header.currentName,
                    "${(header.currentProgress * 100).toInt().coerceIn(0, 99)}%",
                    header.speedBps.takeIf { it > 0L }?.let { stringResource(R.string.gallery_speed, Formatter.formatShortFileSize(LocalContext.current, it)) }
                ).joinToString(" · ")
                else -> stringResource(phaseText(header.phase))
            }
            StatusCard(
                icon = Icons.Default.CloudUpload,
                title = stringResource(R.string.gallery_progress_count, done, total),
                text = line,
                progress = if (header.currentName != null) header.currentProgress else null
            )
        }
        GalleryPolicy.Overall.PENDING -> StatusCard(
            icon = Icons.Default.Schedule,
            title = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting),
            text = header.lastProblem?.let { stringResource(R.string.gallery_last_problem, stringResource(problemText(it))) + (header.lastError?.let { e -> " ($e)" } ?: "") }
                ?: stringResource(R.string.gallery_status_pending_text),
            action = stringResource(R.string.gallery_back_up_now),
            onAction = onBackUpNow,
            warning = header.lastProblem != null
        )
        GalleryPolicy.Overall.FAILED -> StatusCard(
            icon = Icons.Default.ErrorOutline,
            title = pluralStringResource(R.plurals.gallery_failed_count, header.counts.failed, header.counts.failed),
            text = stringResource(R.string.gallery_status_failed_text),
            action = stringResource(R.string.gallery_retry),
            onAction = onRetry,
            warning = true
        )
        GalleryPolicy.Overall.UP_TO_DATE -> if (hasItems) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.gallery_status_up_to_date),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else Spacer(Modifier.height(1.dp))
    }
    if (header.overall != GalleryPolicy.Overall.NOT_SET_UP && header.mediaAccess == MediaAccess.PARTIAL) {
        StatusCard(
            icon = Icons.Default.Lock,
            title = stringResource(R.string.gallery_partial_access),
            text = stringResource(R.string.gallery_partial_access_text),
            action = stringResource(R.string.gallery_manage_access),
            onAction = onOpenBackupSettings
        )
    }
}

@Composable
private fun StatusCard(
    icon: ImageVector,
    title: String,
    text: String,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    progress: Float? = null,
    warning: Boolean = false,
    prominent: Boolean = false
) {
    val container = when {
        warning -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        prominent -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        warning -> MaterialTheme.colorScheme.onErrorContainer
        prominent -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (text.isNotBlank()) {
                        Text(text, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (progress != null) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            if (action != null && onAction != null) {
                Spacer(Modifier.height(10.dp))
                if (prominent) {
                    Button(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(action) }
                } else {
                    FilledTonalButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(action) }
                }
            }
        }
    }
}

@Composable
private fun EmptyFavorites() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 64.dp, start = 32.dp, end = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Default.StarBorder,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.gallery_favorites_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

@Composable
private fun EmptyGallery(overall: GalleryPolicy.Overall) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 48.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Default.PhotoLibrary,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(if (overall == GalleryPolicy.Overall.PAUSED) R.string.gallery_empty_paused else R.string.gallery_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun RestoreDialog(state: GalleryViewModel.RestoreUi, onDismiss: () -> Unit) {
    when (state) {
        GalleryViewModel.RestoreUi.Idle -> Unit
        is GalleryViewModel.RestoreUi.Running -> AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.gallery_restoring)) },
            text = {
                Column {
                    Text(state.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {}
        )
        is GalleryViewModel.RestoreUi.Done -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.gallery_restore_done)) },
            text = { Text(stringResource(R.string.gallery_restore_done_text, state.path)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
        )
        GalleryViewModel.RestoreUi.Mismatch -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.gallery_restore_failed)) },
            text = { Text(stringResource(R.string.gallery_restore_mismatch)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
        )
        GalleryViewModel.RestoreUi.Failed -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.gallery_restore_failed)) },
            text = { Text(stringResource(R.string.gallery_restore_failed_text)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
        )
    }
}

/** What a running pass is doing, before the first file uploads. */
internal fun phaseText(phase: GalleryPhase): Int = when (phase) {
    GalleryPhase.CONNECTING -> R.string.gallery_phase_connecting
    GalleryPhase.PREPARING -> R.string.gallery_phase_preparing
    GalleryPhase.SCANNING -> R.string.gallery_phase_scanning
    GalleryPhase.UPLOADING, GalleryPhase.IDLE -> R.string.gallery_status_backing_up
}

/** Plain-language reason why the last pass stopped. */
internal fun problemText(stop: GalleryStopReason): Int = when (stop) {
    GalleryStopReason.SIGNED_OUT -> R.string.gallery_problem_signed_out
    GalleryStopReason.CHANNEL_UNAVAILABLE -> R.string.gallery_problem_channel
    GalleryStopReason.INDEX_NOT_READY -> R.string.gallery_problem_index
    GalleryStopReason.ACCOUNT_NOT_ACTIVE -> R.string.gallery_problem_account
    GalleryStopReason.NO_PERMISSION -> R.string.gallery_problem_permission
    GalleryStopReason.WAITING_FOR_WIFI -> R.string.gallery_status_waiting_wifi
    GalleryStopReason.WAITING_FOR_MOBILE -> R.string.gallery_status_waiting_mobile
    GalleryStopReason.WAITING_FOR_CHARGING -> R.string.gallery_status_waiting_charging
    GalleryStopReason.OFFLINE -> R.string.gallery_status_offline
    GalleryStopReason.PAUSED -> R.string.gallery_status_paused
    GalleryStopReason.NONE -> R.string.gallery_result_ok
    GalleryStopReason.ERROR -> R.string.gallery_problem_error
}

/** Name, date and time taken, camera, phone, folder, size and backup state of one item. */
@Composable
internal fun GalleryDetailsDialog(item: GalleryItemUi, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val rows = ArrayList<Pair<String, String>>()
    when (item) {
        is GalleryItemUi.Cloud -> {
            val r = item.row
            rows += stringResource(R.string.gallery_details_taken) to takenText(GalleryViewModel.captureOf(r))
            r.cameraModel?.let { rows += stringResource(R.string.gallery_details_camera) to it }
            r.folderName?.let { rows += stringResource(R.string.gallery_details_folder) to it }
            rows += stringResource(R.string.gallery_details_size) to Formatter.formatFileSize(context, r.byteLength)
            r.deviceModel?.let { rows += stringResource(R.string.gallery_details_device) to it }
            rows += stringResource(R.string.gallery_details_status) to stringResource(R.string.gallery_state_backed_up)
        }
        is GalleryItemUi.Local -> {
            val r = item.row
            rows += stringResource(R.string.gallery_details_taken) to takenText(GalleryViewModel.captureOf(r))
            rows += stringResource(R.string.gallery_details_folder) to r.bucketName
            rows += stringResource(R.string.gallery_details_size) to Formatter.formatFileSize(context, r.sizeBytes)
            val state = when (r.status) {
                GalleryStatus.UPLOADING -> R.string.gallery_state_uploading
                GalleryStatus.FAILED -> R.string.gallery_state_failed
                GalleryStatus.BLOCKED_ORIGINAL -> R.string.gallery_state_blocked
                GalleryStatus.SKIPPED -> R.string.gallery_state_skipped
                GalleryStatus.REMOVED -> R.string.gallery_state_removed
                else -> R.string.gallery_state_waiting
            }
            rows += stringResource(R.string.gallery_details_status) to stringResource(state) + (r.lastError?.takeIf { r.status == GalleryStatus.FAILED }?.let { " ($it)" } ?: "")
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.displayName, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                rows.forEach { (k, v) ->
                    Column {
                        Text(k, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(v, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
    )
}

/** "Sat, 15 Jun 2024, 23:30" in the camera's local time when known (with its UTC offset), else the phone's. */
@Composable
private fun takenText(capture: CaptureTime): String {
    if (!capture.isKnown) return stringResource(R.string.gallery_date_unknown)
    val locale = Locale.getDefault()
    return remember(capture, locale) {
        val pattern = DateFormat.getBestDateTimePattern(locale, "EEEdMMMyyyy jmm")
        val local = capture.localWallClockMs
        val text = if (local != null) {
            java.text.SimpleDateFormat(pattern, locale).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(java.util.Date(local))
        } else {
            java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(capture.instantMs ?: 0L))
        }
        val offset = capture.offsetMinutes?.let { " (UTC" + CaptureTimeParser.formatOffset(it) + ")" } ?: ""
        text + offset
    }
}
