package com.awd.teledrive.ui.screens.vault

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.awd.teledrive.R
import com.awd.teledrive.vault.VaultBiometric
import com.awd.teledrive.vault.VaultPasswordPolicy
import com.awd.teledrive.vault.RecoveryCode
import kotlinx.coroutines.delay

@Composable
fun VaultUnlockScreen(viewModel: VaultViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    var showRecovery by remember { mutableStateOf(false) }
    val busy by viewModel.busy.collectAsState()
    val message by viewModel.unlockMessage.collectAsState()
    val lockedUntil by viewModel.lockedUntil.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }

    IntruderCaptureEffect(viewModel)

    // Counts the wrong-password wait down.
    LaunchedEffect(lockedUntil) {
        while (lockedUntil > System.currentTimeMillis()) {
            now = System.currentTimeMillis()
            delay(1000)
        }
        now = System.currentTimeMillis()
    }
    val waitSeconds = ((lockedUntil - now) / 1000L).coerceAtLeast(0L)

    val bioTitle = stringResource(R.string.vault_bio_title)
    val bioSubtitle = stringResource(R.string.vault_bio_subtitle)
    val bioNegative = stringResource(R.string.vault_bio_use_password)
    val canUseFingerprint = viewModel.manager.biometricEnabled() && VaultBiometric.isAvailable(context)

    fun askFingerprint() {
        val activity = context.findFragmentActivity() ?: return
        val saved = viewModel.manager.readBiometricKey() ?: return
        val cipher = VaultBiometric.decryptCipher(viewModel.manager.biometricAlias(), saved.first)
        if (cipher == null) {
            // A new fingerprint was added on the phone: the old shortcut is no longer valid.
            viewModel.manager.clearBiometric()
            return
        }
        VaultBiometric.authenticate(
            activity, cipher, bioTitle, bioSubtitle, bioNegative,
            onSuccess = { c ->
                try {
                    viewModel.manager.unlockWithKey(c.doFinal(saved.second))
                } catch (_: Exception) {
                    viewModel.manager.clearBiometric()
                }
            },
            onError = { _, _ -> }
        )
    }

    LaunchedEffect(Unit) {
        if (canUseFingerprint) askFingerprint()
    }

    Scaffold(topBar = { VaultTopBar(stringResource(R.string.vault_title), onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.height(24.dp))
            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(64.dp))
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.vault_locked_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.vault_locked_hint), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))
            PasswordField(
                value = password,
                onValueChange = {
                    password = it
                    if (message != null) viewModel.clearUnlockMessage()
                },
                label = stringResource(R.string.vault_password),
                isError = message is UnlockMessage.Wrong,
                enabled = !busy && waitSeconds == 0L
            )
            when (val m = message) {
                is UnlockMessage.Wrong -> Text(
                    stringResource(R.string.vault_wrong_password, m.failedInARow),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
                is UnlockMessage.Failed -> Text(
                    stringResource(R.string.vault_unlock_failed),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
                else -> Unit
            }
            if (waitSeconds > 0L) {
                Text(
                    stringResource(R.string.vault_wait, waitSeconds),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { viewModel.unlock(password) },
                enabled = password.isNotEmpty() && !busy && waitSeconds == 0L,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.vault_unlock))
            }
            if (canUseFingerprint) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { askFingerprint() }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Fingerprint, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.vault_use_fingerprint))
                }
            }
            TextButton(onClick = { showRecovery = true }) { Text(stringResource(R.string.vault_forgot_password)) }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showRecovery) {
        RecoveryDialog(viewModel = viewModel, busy = busy, message = message, onDismiss = { showRecovery = false })
    }
}

/** Forgot the password: the recovery code opens the vault, then a new password is chosen. */
@Composable
private fun RecoveryDialog(viewModel: VaultViewModel, busy: Boolean, message: UnlockMessage?, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val check = VaultPasswordPolicy.check(password)
    val matches = password == confirm && confirm.isNotEmpty()
    val codeOk = RecoveryCode.normalize(code) != null

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.vault_recover_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.vault_recover_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.uppercase().take(29) },
                    label = { Text(stringResource(R.string.vault_recover_code)) },
                    singleLine = true,
                    isError = message is UnlockMessage.RecoveryFailed,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                if (message is UnlockMessage.RecoveryFailed) {
                    Text(stringResource(R.string.vault_recover_wrong), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (message is UnlockMessage.LockedOut) {
                    Text(stringResource(R.string.vault_wait_generic), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                PasswordField(password, { password = it }, stringResource(R.string.vault_new_password), enabled = !busy)
                PasswordRules(password)
                Spacer(Modifier.height(8.dp))
                PasswordField(confirm, { confirm = it }, stringResource(R.string.vault_password_confirm), isError = confirm.isNotEmpty() && !matches, enabled = !busy)
            }
        },
        confirmButton = {
            Button(
                onClick = { viewModel.recover(code, password) },
                enabled = codeOk && check.acceptable && matches && !busy
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.vault_recover_button))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.vault_cancel)) }
        }
    )
}
