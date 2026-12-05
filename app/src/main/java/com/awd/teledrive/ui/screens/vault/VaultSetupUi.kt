package com.awd.teledrive.ui.screens.vault

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.LocalTextStyle
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import com.awd.teledrive.R
import com.awd.teledrive.vault.RecoveryCode
import com.awd.teledrive.vault.RecoverySheet
import com.awd.teledrive.vault.SetupResult
import com.awd.teledrive.vault.VaultPasswordPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private const val CONFIRM_WORD = "confirm"

/** The rules list and the strength bar under a "new password" field. */
@Composable
internal fun PasswordRules(password: String) {
    val check = VaultPasswordPolicy.check(password)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        RuleRow(stringResource(R.string.vault_rule_length, VaultPasswordPolicy.MIN_LENGTH), check.longEnough)
        RuleRow(stringResource(R.string.vault_rule_letter), check.hasLetter)
        RuleRow(stringResource(R.string.vault_rule_digit), check.hasDigit)
        RuleRow(stringResource(R.string.vault_rule_symbol), check.hasSymbol)
        if (password.isNotEmpty() && !check.notCommon) {
            Text(stringResource(R.string.vault_rule_common), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (password.isNotEmpty()) {
            val (label, color, fraction) = when (check.strength) {
                VaultPasswordPolicy.Strength.TOO_WEAK -> Triple(R.string.vault_strength_weak, Color(0xFFD32F2F), 0.25f)
                VaultPasswordPolicy.Strength.FAIR -> Triple(R.string.vault_strength_fair, Color(0xFFF57C00), 0.5f)
                VaultPasswordPolicy.Strength.GOOD -> Triple(R.string.vault_strength_good, Color(0xFF388E3C), 0.75f)
                VaultPasswordPolicy.Strength.STRONG -> Triple(R.string.vault_strength_strong, Color(0xFF1B5E20), 1f)
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { fraction }, color = color, modifier = Modifier.fillMaxWidth())
            Text(stringResource(label), color = color, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun RuleRow(text: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        Icon(
            if (ok) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (ok) Color(0xFF388E3C) else MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    enabled: Boolean = true
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        enabled = enabled,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null)
            }
        },
        modifier = modifier.fillMaxWidth()
    )
}

/** First run: choose a password, see the recovery code once, confirm, done. */
@Composable
fun VaultSetupScreen(viewModel: VaultViewModel, onBack: () -> Unit) {
    val draft by viewModel.draft.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val error by viewModel.setupError.collectAsState()
    val current = draft
    if (current == null) {
        PasswordStep(busy = busy, onContinue = viewModel::startSetup, onBack = onBack, viewModel = viewModel)
    } else {
        RecoveryStep(
            code = current.recoveryCode,
            busy = busy,
            error = error,
            onFinish = viewModel::finishSetup,
            onBack = viewModel::backToPassword,
            viewModel = viewModel
        )
    }
}

@Composable
private fun PasswordStep(busy: Boolean, onContinue: (String) -> Unit, onBack: () -> Unit, viewModel: VaultViewModel) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val check = VaultPasswordPolicy.check(password)
    val matches = password == confirm && confirm.isNotEmpty()

    val importKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        viewModel.holdLock(false)
        if (uri != null) {
            val bytes = try { viewModel.manager.readKeyBackupFrom(uri) } catch (_: Exception) { null }
            if (bytes != null) viewModel.importKeyBackup(bytes)
        }
    }

    Scaffold(topBar = { VaultTopBar(stringResource(R.string.vault_setup_title), onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.vault_setup_intro), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            PasswordField(password, { password = it }, stringResource(R.string.vault_password), enabled = !busy)
            PasswordRules(password)
            Spacer(Modifier.height(12.dp))
            PasswordField(confirm, { confirm = it }, stringResource(R.string.vault_password_confirm), isError = confirm.isNotEmpty() && !matches, enabled = !busy)
            if (confirm.isNotEmpty() && !matches) {
                Text(stringResource(R.string.vault_password_mismatch), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(
                    stringResource(R.string.vault_forget_warning) + "\n\n" + stringResource(R.string.vault_screenshot_warning),
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { onContinue(password) },
                enabled = check.acceptable && matches && !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.vault_continue))
            }
            TextButton(onClick = {
                viewModel.holdLock(true)
                importKey.launch(arrayOf("*/*"))
            }) { Text(stringResource(R.string.vault_use_key_backup)) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Shows the recovery code once. Screenshots are allowed here (the owner asked for that). */
@Composable
internal fun RecoveryStep(
    code: String,
    busy: Boolean,
    error: SetupResult?,
    onFinish: () -> Unit,
    onBack: () -> Unit,
    viewModel: VaultViewModel
) {
    DisposableEffect(Unit) {
        viewModel.setAllowScreenshots(true)
        onDispose { viewModel.setAllowScreenshots(false) }
    }
    var typed by remember { mutableStateOf("") }
    // The owner asked for a simple check: typing the word "confirm" (any upper/lower case) finishes.
    val confirmed = typed.trim().equals(CONFIRM_WORD, ignoreCase = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember(code) { mutableStateOf(false) }

    // Finishing first saves the recovery sheet (PDF + picture) unless it was saved already. When
    // neither file could be saved, the code stays on screen with a hint and the next tap finishes.
    val finish: () -> Unit = finish@{
        if (!confirmed || busy || saving) return@finish
        if (saveFailed || RecoverySheet.isSaved(code)) {
            onFinish()
            return@finish
        }
        saving = true
        val texts = recoverySheetTexts(context)
        scope.launch {
            val result = withContext(Dispatchers.IO) { RecoverySheet.saveAll(context, code, texts, inUse = false) }
            saving = false
            Toast.makeText(context, recoverySheetMessage(context, result), Toast.LENGTH_LONG).show()
            if (result.any) onFinish() else saveFailed = true
        }
    }

    Scaffold(topBar = { VaultTopBar(stringResource(R.string.vault_recovery_title), onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            RecoveryCodeBlock(code, inUse = false)
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.vault_recovery_autosave),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it.take(20) },
                placeholder = {
                    Text(
                        stringResource(R.string.vault_recovery_confirm_label),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                textStyle = LocalTextStyle.current.copy(textAlign = TextAlign.Center),
                singleLine = true,
                enabled = !busy && !saving,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { finish() }),
                modifier = Modifier.fillMaxWidth()
            )
            if (saveFailed) {
                Text(
                    stringResource(R.string.vault_sheet_failed_finish),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
            }
            if (error != null) {
                Text(
                    stringResource(if (error == SetupResult.ALREADY_EXISTS) R.string.vault_notice_already_exists else R.string.vault_setup_upload_failed),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(onClick = finish, enabled = confirmed && !busy && !saving, modifier = Modifier.fillMaxWidth()) {
                if (busy || saving) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.vault_recovery_finish))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Texts of the recovery sheet in the app's language, with the current date and time. */
internal fun recoverySheetTexts(context: Context): RecoverySheet.Texts {
    val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
    val date = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT, locale).format(Date())
    return RecoverySheet.Texts(
        subtitle = context.getString(R.string.vault_sheet_subtitle),
        codeLabel = context.getString(R.string.vault_sheet_code_label),
        created = context.getString(R.string.vault_sheet_created, date),
        keepTitle = context.getString(R.string.vault_sheet_keep_title),
        keepBody = context.getString(R.string.vault_sheet_keep_body),
        keysTitle = context.getString(R.string.vault_sheet_keys_title),
        keysBody = context.getString(R.string.vault_sheet_keys_body),
        shareBody = context.getString(R.string.vault_sheet_share_body),
        footer = context.getString(R.string.vault_sheet_footer)
    )
}

internal fun recoverySheetMessage(context: Context, result: RecoverySheet.Result): String = context.getString(
    when {
        result.pdf && result.picture -> R.string.vault_sheet_saved_both
        result.pdf -> R.string.vault_sheet_saved_pdf
        result.picture -> R.string.vault_sheet_saved_picture
        else -> R.string.vault_sheet_failed
    }
)

/**
 * The code in big letters, how to keep it, and the "save PDF and picture" button with its warning.
 * [inUse] is false during setup (the code does not work until the Vault is created).
 */
@Composable
internal fun RecoveryCodeBlock(code: String, inUse: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }

    Text(stringResource(R.string.vault_recovery_intro), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    Spacer(Modifier.height(12.dp))
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            RecoveryCode.format(code).split("-").forEach { group ->
                Text(
                    group,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 28.sp,
                    letterSpacing = 3.sp
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = {
            if (saving) return@OutlinedButton
            saving = true
            val texts = recoverySheetTexts(context)
            scope.launch {
                val result = withContext(Dispatchers.IO) { RecoverySheet.saveAll(context, code, texts, inUse) }
                saving = false
                Toast.makeText(context, recoverySheetMessage(context, result), Toast.LENGTH_LONG).show()
            }
        },
        enabled = !saving,
        modifier = Modifier.fillMaxWidth()
    ) { Text(stringResource(R.string.vault_recovery_save_sheet)) }
    Spacer(Modifier.height(12.dp))
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.vault_recovery_warn_paper), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.vault_recovery_warn_telegram), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.vault_screenshot_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.vault_recovery_warn_picture), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}
