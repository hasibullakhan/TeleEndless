package com.awd.teledrive.ui.screens.gallery

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.LinearProgressIndicator
import android.text.format.DateUtils
import android.text.format.Formatter
import com.awd.teledrive.gallery.GalleryEngineState
import com.awd.teledrive.gallery.GalleryLocation
import com.awd.teledrive.gallery.GalleryPhase
import com.awd.teledrive.gallery.GalleryStopReason
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.awd.teledrive.R
import com.awd.teledrive.gallery.GalleryPolicy
import com.awd.teledrive.gallery.MediaAccess
import com.awd.teledrive.gallery.PhoneFolder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryBackupSettingsScreen(
    onBack: () -> Unit,
    onSetupComplete: () -> Unit,
    onOpenTrash: () -> Unit = {},
    onOpenStopped: () -> Unit = {},
    viewModel: GalleryBackupViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val loading by viewModel.loadingFolders.collectAsState()
    val access by viewModel.access.collectAsState()
    val originalAccess by viewModel.originalAccess.collectAsState()
    val counts by viewModel.counts.collectAsState()
    val draftMode by viewModel.draftMode.collectAsState()
    val draftSelection by viewModel.draftSelection.collectAsState()
    val engine by viewModel.engineState.collectAsState()
    val lastBackupAt by viewModel.lastBackupAt.collectAsState()
    val lastRun by viewModel.lastRun.collectAsState()
    val remainingBytes by viewModel.remainingBytes.collectAsState()
    val trashCount by viewModel.trashCount.collectAsState()
    val stoppedCount by viewModel.stoppedCount.collectAsState()
    val duplicates by viewModel.duplicates.collectAsState()
    val networkMode = viewModel.networkMode(settings)

    val setupDone = settings.setupDone
    val mode = if (setupDone) settings.mode else draftMode
    val selection = if (setupDone) settings.selectedBuckets else draftSelection

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    GalleryDuplicatesDialog(
        state = duplicates,
        onRemove = { viewModel.removeDuplicates(it) },
        onDismiss = { viewModel.dismissDuplicates() }
    )

    // The long list of phone folders stays folded away until the owner taps "Phone folders", so the
    // settings below it (what, network, quality ...) are not pushed far down the screen.
    var foldersOpen by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        viewModel.refresh()
    }
    val startLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        viewModel.refresh()
        viewModel.startBackup()
        onSetupComplete()
    }
    fun openAppSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
    // Android shows the dialog again (Android 14+: "Select more" / "Allow all"); after repeated
    // refusals it answers at once, and "Open app settings" is the way to change it.
    fun requestAccess() = permissionLauncher.launch(viewModel.permissionsToRequest())

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.gallery_backup)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                modifier = Modifier.statusBarsPadding()
            )
        },
        bottomBar = {
            if (!setupDone) {
                Surface(tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.gallery_not_now)) }
                        Button(
                            onClick = {
                                val needed = viewModel.permissionsToRequest().filter {
                                    androidx.core.content.ContextCompat.checkSelfPermission(context, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                                }
                                if (needed.isEmpty()) {
                                    viewModel.startBackup()
                                    onSetupComplete()
                                } else {
                                    startLauncher.launch(needed.toTypedArray())
                                }
                            },
                            enabled = mode == GalleryPolicy.FolderMode.ALL || selection.isNotEmpty() || access == MediaAccess.NONE,
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.gallery_start_backup)) }
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            item {
                InfoCard(
                    icon = Icons.Default.PhotoLibrary,
                    text = stringResource(R.string.gallery_backup_intro)
                )
            }
            if (setupDone) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = settings.enabled, role = Role.Switch, onValueChange = { viewModel.setEnabled(it) })
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.gallery_backup_toggle), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(if (settings.enabled) R.string.gallery_backup_toggle_on else R.string.gallery_backup_toggle_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = settings.enabled, onCheckedChange = null)
                    }
                }
                item {
                    val mine = engine.slot == settings.slot
                    BackupProgressCard(
                        waiting = counts.waiting,
                        failed = counts.failed,
                        done = counts.done,
                        enabled = settings.enabled,
                        running = mine && engine.running,
                        engine = engine,
                        remainingBytes = remainingBytes,
                        lastBackupAt = lastBackupAt,
                        onRetry = viewModel::retryFailed,
                        onBackUpNow = viewModel::backUpNow
                    )
                }
            }

            // Access to photos and videos.
            if (access != MediaAccess.FULL) {
                item {
                    ActionCard(
                        icon = Icons.Default.Lock,
                        title = stringResource(if (access == MediaAccess.NONE) R.string.gallery_status_no_permission else R.string.gallery_partial_access),
                        text = stringResource(if (access == MediaAccess.NONE) R.string.gallery_status_no_permission_text else R.string.gallery_partial_access_text),
                        action = stringResource(R.string.gallery_allow_access),
                        onAction = ::requestAccess,
                        secondary = stringResource(R.string.gallery_open_app_settings),
                        onSecondary = ::openAppSettings
                    )
                }
            }
            if (!originalAccess) {
                item {
                    ActionCard(
                        icon = Icons.Default.LocationOn,
                        title = stringResource(R.string.gallery_status_original_access),
                        text = stringResource(R.string.gallery_original_access_explain),
                        action = stringResource(R.string.gallery_allow_access),
                        onAction = ::requestAccess,
                        secondary = stringResource(R.string.gallery_open_app_settings),
                        onSecondary = ::openAppSettings
                    )
                }
            }

            item { SectionTitle(stringResource(R.string.gallery_folders_title)) }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_mode_selected),
                    subtitle = stringResource(R.string.gallery_mode_selected_desc),
                    selected = mode == GalleryPolicy.FolderMode.SELECTED,
                    onClick = {
                        viewModel.setMode(GalleryPolicy.FolderMode.SELECTED)
                        foldersOpen = true
                    }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_mode_all),
                    subtitle = stringResource(R.string.gallery_mode_all_desc),
                    selected = mode == GalleryPolicy.FolderMode.ALL,
                    onClick = { viewModel.setMode(GalleryPolicy.FolderMode.ALL) }
                )
            }
            // Coverage (what is included right now) + the folder list, folded by default.
            item {
                val included = if (mode == GalleryPolicy.FolderMode.ALL) folders else folders.filter { it.bucketKey in selection }
                val photos = included.sumOf { it.photoCount }
                val videos = included.sumOf { it.videoCount }
                val coverage = if (access == MediaAccess.NONE) stringResource(R.string.gallery_coverage_no_access)
                else stringResource(
                    R.string.gallery_coverage,
                    pluralStringResource(R.plurals.gallery_folder_count, included.size, included.size),
                    pluralStringResource(R.plurals.gallery_photo_count, photos, photos),
                    pluralStringResource(R.plurals.gallery_video_count, videos, videos)
                )
                Surface(
                    onClick = { foldersOpen = !foldersOpen },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Icon(Icons.Default.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.gallery_folders_list_title, folders.size),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                coverage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                stringResource(if (foldersOpen) R.string.gallery_folders_tap_hide else R.string.gallery_folders_tap_show),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        Icon(
                            if (foldersOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (foldersOpen) {
                if (loading && folders.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                }
                items(folders, key = { it.bucketKey }) { folder ->
                    FolderRow(
                        folder = folder,
                        checked = mode == GalleryPolicy.FolderMode.ALL || folder.bucketKey in selection,
                        enabled = mode == GalleryPolicy.FolderMode.SELECTED,
                        onToggle = { viewModel.toggleFolder(folder.bucketKey) }
                    )
                }
                if (!loading && folders.isEmpty() && access != MediaAccess.NONE) {
                    item {
                        Text(
                            stringResource(R.string.gallery_no_folders_found),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                }
            }

            // What is backed up.
            item { SectionTitle(stringResource(R.string.gallery_what_title)) }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_types_both),
                    subtitle = stringResource(R.string.gallery_types_both_desc),
                    selected = settings.mediaTypes == GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS,
                    onClick = { viewModel.setMediaTypes(GalleryPolicy.MediaTypes.PHOTOS_AND_VIDEOS) }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_types_photos),
                    subtitle = stringResource(R.string.gallery_types_photos_desc),
                    selected = settings.mediaTypes == GalleryPolicy.MediaTypes.PHOTOS_ONLY,
                    onClick = { viewModel.setMediaTypes(GalleryPolicy.MediaTypes.PHOTOS_ONLY) }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_types_videos),
                    subtitle = stringResource(R.string.gallery_types_videos_desc),
                    selected = settings.mediaTypes == GalleryPolicy.MediaTypes.VIDEOS_ONLY,
                    onClick = { viewModel.setMediaTypes(GalleryPolicy.MediaTypes.VIDEOS_ONLY) }
                )
            }
            item {
                SwitchRow(
                    icon = Icons.Default.History,
                    title = stringResource(R.string.gallery_existing_title),
                    subtitle = stringResource(if (settings.onlyNewSinceSec == 0L) R.string.gallery_existing_on else R.string.gallery_existing_off),
                    checked = settings.onlyNewSinceSec == 0L,
                    onCheckedChange = { viewModel.setOnlyNew(!it) }
                )
            }

            // Where new backups are kept. Items already backed up stay where they are.
            item { SectionTitle(stringResource(R.string.gallery_location_title)) }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_location_saved),
                    subtitle = stringResource(R.string.gallery_location_saved_desc),
                    selected = settings.location == GalleryLocation.SAVED_MESSAGES,
                    onClick = { viewModel.setLocation(GalleryLocation.SAVED_MESSAGES) }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_location_channel),
                    subtitle = stringResource(R.string.gallery_location_channel_desc),
                    selected = settings.location == GalleryLocation.CHANNEL,
                    onClick = { viewModel.setLocation(GalleryLocation.CHANNEL) }
                )
            }
            item {
                Text(
                    stringResource(R.string.gallery_location_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }

            // Gallery's own network and battery rules.
            item { SectionTitle(stringResource(R.string.gallery_network_title)) }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_network_wifi_mobile),
                    subtitle = stringResource(R.string.gallery_network_wifi_mobile_desc),
                    selected = networkMode == GalleryPolicy.NetworkMode.WIFI_AND_MOBILE,
                    onClick = { viewModel.setNetworkMode(GalleryPolicy.NetworkMode.WIFI_AND_MOBILE) }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_network_wifi_only_opt),
                    subtitle = stringResource(R.string.gallery_network_wifi_only_desc),
                    selected = networkMode == GalleryPolicy.NetworkMode.WIFI_ONLY,
                    onClick = { viewModel.setNetworkMode(GalleryPolicy.NetworkMode.WIFI_ONLY) }
                )
            }
            item {
                ModeRow(
                    title = stringResource(R.string.gallery_network_mobile_only),
                    subtitle = stringResource(R.string.gallery_network_mobile_only_desc),
                    selected = networkMode == GalleryPolicy.NetworkMode.MOBILE_ONLY,
                    onClick = { viewModel.setNetworkMode(GalleryPolicy.NetworkMode.MOBILE_ONLY) }
                )
            }
            item {
                SwitchRow(
                    icon = Icons.Default.BatteryChargingFull,
                    title = stringResource(R.string.gallery_charging_only),
                    subtitle = stringResource(R.string.gallery_charging_only_desc),
                    checked = settings.chargingOnly,
                    onCheckedChange = { viewModel.setChargingOnly(it) }
                )
            }

            item { SectionTitle(stringResource(R.string.gallery_quality_title)) }
            item {
                InfoCard(icon = Icons.Default.HighQuality, text = stringResource(R.string.gallery_metadata_note))
            }
            item {
                InfoCard(icon = Icons.Default.Info, text = stringResource(R.string.gallery_one_way_note))
            }
            if (setupDone) {
                item { SectionTitle(stringResource(R.string.gallery_deleted_section)) }
                item {
                    GalleryLinkRow(
                        icon = Icons.Default.DeleteOutline,
                        title = stringResource(R.string.gallery_trash_title),
                        subtitle = pluralStringResource(R.plurals.gallery_trash_row_sub, trashCount, trashCount),
                        onClick = onOpenTrash
                    )
                }
                item {
                    GalleryLinkRow(
                        icon = Icons.Default.CloudOff,
                        title = stringResource(R.string.gallery_stopped_title),
                        subtitle = pluralStringResource(R.plurals.gallery_stopped_row_sub, stoppedCount, stoppedCount),
                        onClick = onOpenStopped
                    )
                }
                item {
                    GalleryLinkRow(
                        icon = Icons.Default.ContentCopy,
                        title = stringResource(R.string.gallery_dupes_title),
                        subtitle = stringResource(R.string.gallery_dupes_row_sub),
                        onClick = { viewModel.checkDuplicates() }
                    )
                }
                item { SectionTitle(stringResource(R.string.gallery_diag_title)) }
                item {
                    val mine = engine.slot == settings.slot && engine.lastRunAt > 0L
                    DiagnosticsCard(
                        lastRunAt = if (mine) engine.lastRunAt else lastRun.at,
                        stop = if (mine) engine.lastStop else lastRun.stop,
                        error = if (mine) engine.lastError else lastRun.error,
                        running = engine.slot == settings.slot && engine.running,
                        phase = engine.phase,
                        lastBackupAt = lastBackupAt
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp)
    )
}

@Composable
private fun InfoCard(icon: ImageVector, text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ActionCard(
    icon: ImageVector,
    title: String,
    text: String,
    action: String,
    onAction: () -> Unit,
    secondary: String? = null,
    onSecondary: (() -> Unit)? = null
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(text, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (secondary != null && onSecondary != null) {
                    OutlinedButton(onClick = onSecondary) { Text(secondary) }
                }
                FilledTonalButton(onClick = onAction) { Text(action) }
            }
        }
    }
}

@Composable
private fun BackupProgressCard(
    waiting: Int,
    failed: Int,
    done: Int,
    enabled: Boolean,
    running: Boolean,
    engine: GalleryEngineState,
    remainingBytes: Long,
    lastBackupAt: Long,
    onRetry: () -> Unit,
    onBackUpNow: () -> Unit
) {
    val context = LocalContext.current
    val total = done + waiting
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                stringResource(R.string.gallery_progress_count, done, total),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { if (total > 0) done.toFloat() / total else 1f },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Text(pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting), style = MaterialTheme.typography.bodyMedium)
            if (failed > 0) {
                Text(
                    pluralStringResource(R.plurals.gallery_failed_count, failed, failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (running) {
                Spacer(Modifier.height(10.dp))
                val name = engine.currentName
                if (name != null) {
                    Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { engine.currentProgress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    val parts = ArrayList<String>()
                    if (engine.currentSize > 0L) {
                        parts += Formatter.formatShortFileSize(context, engine.currentBytes) + " / " + Formatter.formatShortFileSize(context, engine.currentSize)
                    }
                    if (engine.speedBps > 0L) parts += stringResource(R.string.gallery_speed, Formatter.formatShortFileSize(context, engine.speedBps))
                    GalleryPolicy.etaSeconds(remainingBytes, engine.speedBps)?.let { parts += stringResource(R.string.gallery_eta, durationText(it)) }
                    Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(phaseText(engine.phase)), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (lastBackupAt > 0L) stringResource(R.string.gallery_last_backup, timeText(context, lastBackupAt))
                else stringResource(R.string.gallery_last_backup_never),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (enabled) {
                Spacer(Modifier.height(10.dp))
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (failed > 0) OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.gallery_retry)) }
                    FilledTonalButton(onClick = onBackUpNow) { Text(stringResource(R.string.gallery_back_up_now)) }
                }
            }
        }
    }
}

/** Last check, its result and the technical reason, so a stuck backup can be explained. */
@Composable
private fun DiagnosticsCard(
    lastRunAt: Long,
    stop: GalleryStopReason?,
    error: String?,
    running: Boolean,
    phase: GalleryPhase,
    lastBackupAt: Long
) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (running) {
                Text(stringResource(R.string.gallery_diag_running, stringResource(phaseText(phase))), style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                stringResource(R.string.gallery_diag_last_run, if (lastRunAt > 0L) timeText(context, lastRunAt) else "-"),
                style = MaterialTheme.typography.bodyMedium
            )
            if (stop != null) {
                Text(
                    stringResource(R.string.gallery_diag_result, stringResource(problemText(stop))),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (stop.isProblem()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
            }
            if (!error.isNullOrBlank()) {
                Text(
                    stringResource(R.string.gallery_diag_error, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                if (lastBackupAt > 0L) stringResource(R.string.gallery_last_backup, timeText(context, lastBackupAt))
                else stringResource(R.string.gallery_last_backup_never),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** "5 min", "2 h 10 min" (short and rough on purpose: speeds change all the time). */
@Composable
private fun durationText(seconds: Long): String {
    val minutes = (seconds + 59) / 60
    return if (minutes < 60) stringResource(R.string.gallery_duration_min, minutes.toInt().coerceAtLeast(1))
    else stringResource(R.string.gallery_duration_h_min, (minutes / 60).toInt(), (minutes % 60).toInt())
}

private fun timeText(context: android.content.Context, ms: Long): String =
    DateUtils.getRelativeDateTimeString(context, ms, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0).toString()

@Composable
private fun ModeRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun FolderRow(folder: PhoneFolder, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val location = buildString {
        append(folder.relativePath?.trimEnd('/')?.ifBlank { null } ?: folder.name)
        if (!folder.isPrimaryVolume) append(" · ").append(folder.volumeName)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Icon(
            if (folder.isPrimaryVolume) Icons.Default.Folder else Icons.Default.SdCard,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(folder.name.ifBlank { location }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "$location · " + pluralStringResource(R.plurals.gallery_photo_count, folder.photoCount, folder.photoCount) +
                    ", " + pluralStringResource(R.plurals.gallery_video_count, folder.videoCount, folder.videoCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Finding and removing extra cloud copies of the same photos and videos. */
@Composable
private fun GalleryDuplicatesDialog(
    state: GalleryBackupViewModel.DuplicatesUi,
    onRemove: (com.awd.teledrive.gallery.GalleryBackupEngine.DuplicatePlan) -> Unit,
    onDismiss: () -> Unit
) {
    if (state == GalleryBackupViewModel.DuplicatesUi.Idle) return
    val context = LocalContext.current
    val busy = state == GalleryBackupViewModel.DuplicatesUi.Checking || state == GalleryBackupViewModel.DuplicatesUi.Removing
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.gallery_dupes_title)) },
        text = {
            when (state) {
                GalleryBackupViewModel.DuplicatesUi.Checking, GalleryBackupViewModel.DuplicatesUi.Removing -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(14.dp))
                    Text(stringResource(if (state == GalleryBackupViewModel.DuplicatesUi.Checking) R.string.gallery_dupes_checking else R.string.gallery_dupes_removing))
                }
                GalleryBackupViewModel.DuplicatesUi.NotReadable -> Text(stringResource(R.string.gallery_dupes_not_readable))
                GalleryBackupViewModel.DuplicatesUi.NoneFound -> Text(stringResource(R.string.gallery_dupes_none))
                GalleryBackupViewModel.DuplicatesUi.Busy -> Text(stringResource(R.string.gallery_dupes_busy))
                is GalleryBackupViewModel.DuplicatesUi.Done -> Text(pluralStringResource(R.plurals.gallery_dupes_done, state.files, state.files))
                is GalleryBackupViewModel.DuplicatesUi.Found -> Text(
                    pluralStringResource(R.plurals.gallery_dupes_found, state.plan.files, state.plan.files, Formatter.formatShortFileSize(context, state.plan.bytes))
                )
                GalleryBackupViewModel.DuplicatesUi.Idle -> Unit
            }
        },
        confirmButton = {
            if (state is GalleryBackupViewModel.DuplicatesUi.Found) {
                Button(onClick = { onRemove(state.plan) }) { Text(stringResource(R.string.gallery_dupes_remove)) }
            } else if (!busy) {
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
            }
        },
        dismissButton = {
            if (state is GalleryBackupViewModel.DuplicatesUi.Found) {
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
            }
        }
    )
}
