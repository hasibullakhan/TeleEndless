package com.awd.teledrive.ui.screens.vault

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.awd.teledrive.R
import com.awd.teledrive.vault.IntruderCamera
import com.awd.teledrive.vault.VaultNotice
import com.awd.teledrive.vault.VaultState

internal fun Context.findFragmentActivity(): FragmentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is FragmentActivity) return c
        c = c.baseContext
    }
    return null
}

internal fun noticeText(notice: VaultNotice): Int = when (notice) {
    VaultNotice.OFFLINE_LIST -> R.string.vault_notice_offline
    VaultNotice.UPLOAD_FAILED -> R.string.vault_notice_upload_failed
    VaultNotice.TOO_BIG -> R.string.vault_notice_too_big
    VaultNotice.NO_SPACE -> R.string.vault_notice_no_space
    VaultNotice.ACTION_FAILED -> R.string.vault_notice_action_failed
    VaultNotice.OPEN_FAILED -> R.string.vault_notice_open_failed
    VaultNotice.EXPORT_DONE -> R.string.vault_notice_export_done
    VaultNotice.EXPORT_FAILED -> R.string.vault_notice_export_failed
    VaultNotice.KEY_NOT_SAVED -> R.string.vault_notice_key_not_saved
    VaultNotice.KEY_SAVED -> R.string.vault_notice_key_saved
    VaultNotice.KEY_FILE_INVALID -> R.string.vault_notice_key_file_invalid
    VaultNotice.ALREADY_EXISTS -> R.string.vault_notice_already_exists
    VaultNotice.UPLOADS_CANCELLED_ACCOUNT_SWITCH -> R.string.vault_notice_uploads_cancelled_account_switch
}

/**
 * The Vault: a locked area inside TeleNest. Everything is encrypted on the phone before it goes to
 * the account's Saved Messages. The screen leaves the Vault locked whenever the owner exits it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    onBack: () -> Unit,
    onOpenVideo: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit,
    viewModel: VaultViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(Unit) { viewModel.onEnter() }
    LaunchedEffect(Unit) {
        viewModel.events.collect { notice ->
            Toast.makeText(context, context.getString(noticeText(notice)), Toast.LENGTH_LONG).show()
        }
    }

    // Once the owner leaves, nothing of the Vault is shown again while the screen slides away:
    // showing the lock screen here asked for the fingerprint on the way out.
    var leaving by remember { mutableStateOf(false) }
    val leave: () -> Unit = {
        if (!leaving) {
            leaving = true
            viewModel.leave()
            onBack()
        }
    }
    BackHandler(enabled = !leaving) {
        if (state !is VaultState.Unlocked || !viewModel.goUp()) leave()
    }

    if (leaving) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        return
    }

    when (state) {
        VaultState.Loading -> Scaffold(topBar = { VaultTopBar(stringResource(R.string.vault_title), leave) }) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        VaultState.NeedsNetwork -> Scaffold(topBar = { VaultTopBar(stringResource(R.string.vault_title), leave) }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
            ) {
                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.padding(bottom = 16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.vault_needs_network), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.vault_needs_network_hint), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(20.dp))
                Button(onClick = { viewModel.onEnter() }) { Text(stringResource(R.string.vault_retry)) }
            }
        }
        VaultState.NotSetUp -> VaultSetupScreen(viewModel, onBack = leave)
        VaultState.Locked -> VaultUnlockScreen(viewModel, onBack = leave)
        VaultState.Unlocked -> VaultBrowser(
            viewModel = viewModel,
            onLeave = leave,
            onOpenVideo = onOpenVideo,
            onOpenPdf = onOpenPdf,
            onOpenText = onOpenText
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vault_back)) }
        }
    )
}

/** Takes the intruder picture when the view model asks for it (camera permission required, never blocks unlock). */
@Composable
internal fun IntruderCaptureEffect(viewModel: VaultViewModel) {
    val capture by viewModel.captureIntruder.collectAsState()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(capture) {
        if (capture) {
            viewModel.consumeCapture()
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (granted) IntruderCamera.capture(context, owner) { jpeg -> viewModel.saveIntruderShot(jpeg) }
        }
    }
}

@Composable
internal fun SmallTextButton(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(text) }
}
