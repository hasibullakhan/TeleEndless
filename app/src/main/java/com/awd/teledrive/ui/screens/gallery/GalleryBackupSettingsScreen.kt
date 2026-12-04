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
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Wifi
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
    viewModel: GalleryBackupViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val loading by viewModel.loadingFolders.collectAsState()
    val access by viewModel.access.collectAsState()
    val originalAccess by viewModel.originalAccess.collectAsState()
    val wifiOnly by viewModel.wifiOnly.collectAsState()
    val counts by viewModel.counts.collectAsState()
    val draftMode by viewModel.draftMode.collectAsState()
    val draftSelection by viewModel.draftSelection.collectAsState()

    val setupDone = settings.setupDone
    val mode = if (setupDone) settings.mode else draftMode
    val selection = if (setupDone) settings.selectedBuckets else draftSelection

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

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
                    StatusSummary(
                        waiting = counts.waiting,
                        failed = counts.failed,
                        done = counts.done,
                        enabled = settings.enabled,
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
                    onClick = { viewModel.setMode(GalleryPolicy.FolderMode.SELECTED) }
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
            item { HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) }

            // Coverage: what is actually included right now.
            item {
                val included = if (mode == GalleryPolicy.FolderMode.ALL) folders else folders.filter { it.bucketKey in selection }
                val photos = included.sumOf { it.photoCount }
                val videos = included.sumOf { it.videoCount }
                Text(
                    text = if (access == MediaAccess.NONE) stringResource(R.string.gallery_coverage_no_access)
                    else stringResource(
                        R.string.gallery_coverage,
                        pluralStringResource(R.plurals.gallery_folder_count, included.size, included.size),
                        pluralStringResource(R.plurals.gallery_photo_count, photos, photos),
                        pluralStringResource(R.plurals.gallery_video_count, videos, videos)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }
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

            item { SectionTitle(stringResource(R.string.gallery_network_title)) }
            item {
                InfoCard(
                    icon = Icons.Default.Wifi,
                    text = stringResource(if (wifiOnly) R.string.gallery_network_wifi_only else R.string.gallery_network_any)
                )
            }
            item {
                InfoCard(icon = Icons.Default.Info, text = stringResource(R.string.gallery_one_way_note))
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
private fun StatusSummary(
    waiting: Int,
    failed: Int,
    done: Int,
    enabled: Boolean,
    onRetry: () -> Unit,
    onBackUpNow: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(pluralStringResource(R.plurals.gallery_done_count, done, done), style = MaterialTheme.typography.bodyMedium)
            Text(pluralStringResource(R.plurals.gallery_waiting_count, waiting, waiting), style = MaterialTheme.typography.bodyMedium)
            if (failed > 0) {
                Text(
                    pluralStringResource(R.plurals.gallery_failed_count, failed, failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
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
