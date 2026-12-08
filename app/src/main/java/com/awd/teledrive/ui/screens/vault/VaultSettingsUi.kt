package com.awd.teledrive.ui.screens.vault

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.awd.teledrive.R
import com.awd.teledrive.vault.IntruderShot
import com.awd.teledrive.vault.RecoverySheet
import com.awd.teledrive.vault.VaultBiometric
import com.awd.teledrive.vault.VaultEntry
import com.awd.teledrive.vault.VaultPasswordPolicy
import com.awd.teledrive.vault.VaultPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultTrash(viewModel: VaultViewModel) {
    val context = LocalContext.current
    val items by viewModel.trash.collectAsState()
    var menuOpen by remember { mutableStateOf(false) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<VaultEntry?>(null) }

    androidx.activity.compose.BackHandler { viewModel.setShowTrash(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vault_trash)) },
                navigationIcon = {
                    IconButton(onClick = { viewModel.setShowTrash(false) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vault_back))
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.vault_empty_trash)) }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.vault_empty_trash)) }, onClick = { menuOpen = false; confirmEmpty = true })
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Text(
                stringResource(R.string.vault_trash_hint, VaultPolicy.TRASH_DAYS),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
            if (items.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.vault_trash_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(items, key = { it.id }) { entry ->
                        val days: Int? = if (entry.trashedAt > 0L) {
                            val left = VaultPolicy.TRASH_DAYS - ((System.currentTimeMillis() / 1000L - entry.trashedAt) / 86400L).toInt()
                            left.coerceAtLeast(0)
                        } else null
                        ListItem(
                            leadingContent = {
                                Icon(entryIcon(entry), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            },
                            headlineContent = { Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                val size = (entry as? VaultEntry.File)?.let { Formatter.formatShortFileSize(context, it.size) + "  ·  " } ?: ""
                                Text(size + if (days != null) stringResource(R.string.vault_days_left, days) else "")
                            },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = { viewModel.restore(listOf(entry)) }) {
                                        Icon(Icons.Default.RestoreFromTrash, contentDescription = stringResource(R.string.vault_restore))
                                    }
                                    IconButton(onClick = { confirmDelete = entry }) {
                                        Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.vault_delete_forever))
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { confirmEmpty = false },
            title = { Text(stringResource(R.string.vault_empty_trash)) },
            text = { Text(stringResource(R.string.vault_delete_forever_text)) },
            confirmButton = { TextButton(onClick = { confirmEmpty = false; viewModel.emptyTrash() }) { Text(stringResource(R.string.vault_delete_forever)) } },
            dismissButton = { TextButton(onClick = { confirmEmpty = false }) { Text(stringResource(R.string.vault_cancel)) } }
        )
    }
    confirmDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.vault_delete_forever)) },
            text = { Text(stringResource(R.string.vault_delete_forever_text)) },
            confirmButton = { TextButton(onClick = { confirmDelete = null; viewModel.deleteForever(listOf(target)) }) { Text(stringResource(R.string.vault_delete_forever)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.vault_cancel)) } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultSettings(viewModel: VaultViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = viewModel.manager

    var bioOn by remember { mutableStateOf(manager.biometricEnabled()) }
    var intruderOn by remember { mutableStateOf(manager.intruderEnabled()) }
    var showChangePassword by remember { mutableStateOf(false) }
    var showNewCode by remember { mutableStateOf(false) }
    var newCode by remember { mutableStateOf<String?>(null) }
    var showIntruders by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }

    androidx.activity.compose.BackHandler { viewModel.setShowSettings(false) }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.holdLock(false)
        if (granted) {
            manager.setIntruderEnabled(true)
            intruderOn = true
        } else {
            message = R.string.vault_intruder_need_camera
        }
    }
    val saveKeyFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        viewModel.holdLock(false)
        if (uri != null) {
            message = if (manager.writeKeyBackupTo(uri)) R.string.vault_notice_key_saved else R.string.vault_notice_key_not_saved
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vault_settings)) },
                navigationIcon = {
                    IconButton(onClick = { viewModel.setShowSettings(false) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vault_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            // Fingerprint
            if (VaultBiometric.isAvailable(context)) {
                SettingRow(
                    title = stringResource(R.string.vault_set_fingerprint),
                    hint = stringResource(R.string.vault_set_fingerprint_hint),
                    checked = bioOn,
                    onChecked = { want ->
                        if (!want) {
                            manager.clearBiometric()
                            VaultBiometric.deleteKey(manager.biometricAlias())
                            bioOn = false
                        } else {
                            val activity = context.findFragmentActivity()
                            val vaultKey = manager.currentVaultKeyCopy()
                            val cipher = VaultBiometric.encryptCipher(manager.biometricAlias())
                            if (activity == null || vaultKey == null || cipher == null) {
                                message = R.string.vault_set_fingerprint_failed
                            } else {
                                VaultBiometric.authenticate(
                                    activity = activity,
                                    cipher = cipher,
                                    title = context.getString(R.string.vault_bio_title),
                                    subtitle = null,
                                    negativeText = context.getString(R.string.vault_cancel),
                                    onSuccess = { c ->
                                        try {
                                            val wrapped = c.doFinal(vaultKey)
                                            manager.saveBiometricKey(c.iv, wrapped)
                                            bioOn = true
                                        } catch (_: Exception) {
                                            message = R.string.vault_set_fingerprint_failed
                                        } finally {
                                            vaultKey.fill(0)
                                        }
                                    },
                                    onError = { _, _ ->
                                        vaultKey.fill(0)
                                        message = R.string.vault_set_fingerprint_failed
                                    }
                                )
                            }
                        }
                    }
                )
                HorizontalDivider()
            }

            // Intruder alert
            SettingRow(
                title = stringResource(R.string.vault_intruder),
                hint = stringResource(R.string.vault_intruder_hint, VaultPolicy.INTRUDER_EVERY),
                checked = intruderOn,
                onChecked = { want ->
                    if (!want) {
                        manager.setIntruderEnabled(false)
                        intruderOn = false
                    } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        manager.setIntruderEnabled(true)
                        intruderOn = true
                    } else {
                        viewModel.holdLock(true)
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
            )
            TextButton(onClick = { showIntruders = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.vault_intruder_photos))
            }
            HorizontalDivider()

            ActionRow(stringResource(R.string.vault_change_password), stringResource(R.string.vault_change_password_hint)) { showChangePassword = true }
            HorizontalDivider()
            ActionRow(stringResource(R.string.vault_new_recovery), stringResource(R.string.vault_new_recovery_hint)) { showNewCode = true }
            HorizontalDivider()
            ActionRow(stringResource(R.string.vault_key_backup), stringResource(R.string.vault_key_backup_hint)) {
                viewModel.holdLock(true)
                saveKeyFile.launch("TeleEndless-vault-key.tnvkey")
            }
            HorizontalDivider()
            ActionRow(stringResource(R.string.vault_lock_now), null) {
                viewModel.setShowSettings(false)
                manager.lock()
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    message?.let { id ->
        AlertDialog(
            onDismissRequest = { message = null },
            text = { Text(stringResource(id)) },
            confirmButton = { TextButton(onClick = { message = null }) { Text(stringResource(R.string.vault_ok)) } }
        )
    }

    if (showChangePassword) {
        ChangePasswordDialog(
            onDismiss = { showChangePassword = false },
            onSubmit = { old, new, done ->
                scope.launch {
                    val ok = manager.changePassword(old, new)
                    if (ok) {
                        showChangePassword = false
                        message = R.string.vault_password_changed
                    }
                    done(ok)
                }
            }
        )
    }

    if (showNewCode) {
        AlertDialog(
            onDismissRequest = { showNewCode = false },
            title = { Text(stringResource(R.string.vault_new_recovery)) },
            text = { Text(stringResource(R.string.vault_new_recovery_warn)) },
            confirmButton = {
                TextButton(onClick = {
                    showNewCode = false
                    scope.launch {
                        viewModel.setAllowScreenshots(true)
                        val code = manager.newRecoveryCode()
                        if (code == null) { viewModel.setAllowScreenshots(false); message = R.string.vault_notice_action_failed } else newCode = code
                    }
                }) { Text(stringResource(R.string.vault_continue)) }
            },
            dismissButton = { TextButton(onClick = { showNewCode = false }) { Text(stringResource(R.string.vault_cancel)) } }
        )
    }

    newCode?.let { code ->
        var savingSheet by remember(code) { mutableStateOf(false) }
        var sheetFailed by remember(code) { mutableStateOf(false) }
        val close = {
            newCode = null
            viewModel.setAllowScreenshots(false)
        }
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.vault_recovery_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.vault_new_recovery_done), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    RecoveryCodeBlock(code, inUse = true)
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.vault_recovery_autosave), style = MaterialTheme.typography.bodySmall)
                    if (sheetFailed) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.vault_sheet_failed_finish),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                // The new code already works: finishing saves the recovery sheet (PDF + picture)
                // unless it was saved already; if neither file could be saved, the next tap closes.
                TextButton(enabled = !savingSheet, onClick = {
                    if (sheetFailed || RecoverySheet.isSaved(code)) {
                        close()
                    } else {
                        savingSheet = true
                        val texts = recoverySheetTexts(context)
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { RecoverySheet.saveAll(context, code, texts, inUse = true) }
                            savingSheet = false
                            Toast.makeText(context, recoverySheetMessage(context, result), Toast.LENGTH_LONG).show()
                            if (result.any) close() else sheetFailed = true
                        }
                    }
                }) { Text(stringResource(R.string.vault_recovery_finish)) }
            }
        )
    }

    if (showIntruders) {
        IntruderDialog(viewModel, onDismiss = { showIntruders = false })
    }
}

@Composable
private fun SettingRow(title: String, hint: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(hint) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChecked) }
    )
}

@Composable
private fun ActionRow(title: String, hint: String?, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = if (hint != null) ({ Text(hint) }) else null,
        modifier = Modifier.clickableRow(onClick)
    )
}

private fun Modifier.clickableRow(onClick: () -> Unit): Modifier =
    this.then(Modifier.clickable(onClick = onClick))

@Composable
private fun ChangePasswordDialog(onDismiss: () -> Unit, onSubmit: (String, String, (Boolean) -> Unit) -> Unit) {
    var old by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val check = VaultPasswordPolicy.check(new)
    val ready = old.isNotEmpty() && check.acceptable && new == again && !busy
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.vault_change_password)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PasswordField(old, { old = it; failed = false }, stringResource(R.string.vault_old_password), isError = failed, enabled = !busy)
                if (failed) Text(stringResource(R.string.vault_old_password_wrong), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                PasswordField(new, { new = it }, stringResource(R.string.vault_new_password), enabled = !busy)
                PasswordRules(new)
                Spacer(Modifier.height(8.dp))
                PasswordField(again, { again = it }, stringResource(R.string.vault_password_confirm), isError = again.isNotEmpty() && again != new, enabled = !busy)
                if (busy) {
                    Spacer(Modifier.height(8.dp))
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = ready,
                onClick = {
                    busy = true
                    onSubmit(old, new) { ok -> busy = false; failed = !ok }
                }
            ) { Text(stringResource(R.string.vault_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.vault_cancel)) } }
    )
}

@Composable
private fun IntruderDialog(viewModel: VaultViewModel, onDismiss: () -> Unit) {
    val manager = viewModel.manager
    val shots = remember { mutableStateListOf<IntruderShot>().apply { addAll(manager.intruders.list(manager.activeSlotId())) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_intruder_photos)) },
        text = {
            if (shots.isEmpty()) {
                Text(stringResource(R.string.vault_intruder_none))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(shots, key = { it.file.name }) { shot ->
                        val bmp by produceState<ImageBitmap?>(null, shot.file.name) {
                            value = withContext(Dispatchers.IO) {
                                manager.intruders.load(shot)?.let { b ->
                                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                                    BitmapFactory.decodeByteArray(b, 0, b.size, opts)?.asImageBitmap()
                                }
                            }
                        }
                        Column {
                            bmp?.let {
                                Image(it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().height(220.dp))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(shot.takenAt)),
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                IconButton(onClick = { manager.intruders.delete(shot); shots.remove(shot) }) {
                                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.vault_delete))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_close)) } },
        dismissButton = {
            if (shots.isNotEmpty()) {
                TextButton(onClick = { manager.intruders.clear(manager.activeSlotId()); shots.clear() }) { Text(stringResource(R.string.vault_clear)) }
            }
        }
    )
}
