package com.awd.teledrive.ui.screens.gallery

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
    onOpenItem: (GalleryGridRow) -> Unit,
    onOpenBackupSettings: () -> Unit,
    onFirstVisitSetup: () -> Unit,
    viewModel: GalleryViewModel = hiltViewModel()
) {
    val sections by viewModel.sections.collectAsState()
    val itemCount by viewModel.itemCount.collectAsState()
    val header by viewModel.header.collectAsState()
    val restore by viewModel.restore.collectAsState()
    var columns by rememberSaveable { mutableIntStateOf(4) }
    var splitItem by remember { mutableStateOf<GalleryGridRow?>(null) }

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

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.gallery), fontWeight = FontWeight.SemiBold)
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
                    if (itemCount > 0) {
                        IconButton(onClick = { columns = if (columns == 4) 3 else 4 }) {
                            Icon(
                                if (columns == 4) Icons.Default.GridView else Icons.Default.GridOn,
                                contentDescription = stringResource(R.string.gallery_change_grid)
                            )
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
            item(key = "status", span = { GridItemSpan(maxLineSpan) }, contentType = "status") {
                GalleryStatusCard(
                    header = header,
                    hasItems = itemCount > 0,
                    onOpenBackupSettings = onOpenBackupSettings,
                    onResume = viewModel::resume,
                    onRetry = viewModel::retryFailed,
                    onBackUpNow = viewModel::backUpNow
                )
            }
            if (itemCount == 0 && header.overall != GalleryPolicy.Overall.NOT_SET_UP) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }, contentType = "empty") {
                    EmptyGallery(header.overall)
                }
            }
            sections.forEach { section ->
                item(key = "h_${section.key}", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                    SectionHeader(section.day, section.items.size)
                }
                items(items = section.items, key = { "g_${it.chatId}_${it.messageId}" }, contentType = { "tile" }) { row ->
                    GalleryTile(
                        row = row,
                        loadThumbnail = viewModel::thumbnailPath,
                        onClick = { if (row.partCount > 1) splitItem = row else onOpenItem(row) }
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

@Composable
private fun GalleryTile(
    row: GalleryGridRow,
    loadThumbnail: suspend (GalleryGridRow) -> String?,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val path by produceState<String?>(initialValue = null, row.thumbnailFileId, row.thumbnailPath) {
        value = loadThumbnail(row)
    }
    val label = stringResource(if (row.isVideo) R.string.gallery_video_label else R.string.gallery_photo_label, row.displayName)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClickLabel = stringResource(R.string.gallery_open), role = Role.Image, onClick = onClick)
    ) {
        val p = path
        if (p != null) {
            val request = remember(p) {
                ImageRequest.Builder(context).data(File(p)).memoryCacheKey("gallery_$p").crossfade(true).build()
            }
            AsyncImage(model = request, contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                if (row.isVideo) Icons.Default.PlayCircle else Icons.Default.Image,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(28.dp)
            )
        }
        if (row.isVideo || row.partCount > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (row.isVideo) Icon(Icons.Default.PlayCircle, null, tint = Color.White.copy(alpha = 0.92f), modifier = Modifier.size(18.dp))
                if (row.partCount > 1) {
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Default.Layers, null, tint = Color.White.copy(alpha = 0.92f), modifier = Modifier.size(16.dp))
                }
            }
        }
    }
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
        GalleryPolicy.Overall.OFFLINE -> StatusCard(
            icon = Icons.Default.CloudOff,
            title = stringResource(R.string.gallery_status_offline),
            text = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting)
        )
        GalleryPolicy.Overall.BACKING_UP -> StatusCard(
            icon = Icons.Default.CloudUpload,
            title = stringResource(R.string.gallery_status_backing_up),
            text = listOfNotNull(header.currentName, pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting)).joinToString(" · "),
            progress = header.currentProgress
        )
        GalleryPolicy.Overall.PENDING -> StatusCard(
            icon = Icons.Default.Schedule,
            title = pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting),
            text = stringResource(R.string.gallery_status_pending_text),
            action = stringResource(R.string.gallery_back_up_now),
            onAction = onBackUpNow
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
private fun RestoreDialog(state: GalleryViewModel.RestoreUi, onDismiss: () -> Unit) {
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
