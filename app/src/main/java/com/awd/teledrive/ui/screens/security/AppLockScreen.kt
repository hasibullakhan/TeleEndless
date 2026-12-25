package com.awd.teledrive.ui.screens.security

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.fragment.app.FragmentActivity
import com.awd.teledrive.R
import com.awd.teledrive.core.DeviceLock

/**
 * Full-screen cover shown while TeleNest is locked. It is its own window, so it also covers any
 * menu or dialog that was open, and the user comes back to exactly where they were after unlocking.
 */
@Composable
fun AppLockScreen(viewModel: SecurityViewModel) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val title = stringResource(R.string.app_lock_prompt_title)
    val subtitle = stringResource(R.string.app_lock_prompt_subtitle)
    val interaction = remember { MutableInteractionSource() }

    val hasBiometric = remember { DeviceLock.hasBiometric(context) }

    // Returns false when there is no screen lock at all; then the app simply opens.
    fun ensureLockAvailable(): Boolean {
        if (DeviceLock.isAvailable(context)) return true
        // The phone's screen lock was removed: there is nothing to verify against.
        // Unlock instead of trapping the owner outside their own files.
        Toast.makeText(context, context.getString(R.string.app_lock_no_screen_lock), Toast.LENGTH_LONG).show()
        viewModel.unlock()
        return false
    }

    fun promptFingerprint() {
        if (activity == null || !ensureLockAvailable()) return
        viewModel.onAuthStarted()
        DeviceLock.authenticate(
            activity = activity,
            title = title,
            subtitle = subtitle,
            onSuccess = { viewModel.unlock() },
            onFailure = { _, _ -> viewModel.onAuthFinished() }
        )
    }

    fun promptPin() {
        if (activity == null || !ensureLockAvailable()) return
        viewModel.onAuthStarted()
        DeviceLock.authenticateWithCredential(
            activity = activity,
            title = title,
            subtitle = subtitle,
            onSuccess = { viewModel.unlock() },
            onFailure = { _, _ -> viewModel.onAuthFinished() }
        )
    }

    // Opens the fingerprint sheet right away when one is set up, otherwise the PIN screen.
    LaunchedEffect(Unit) { if (hasBiometric) promptFingerprint() else promptPin() }

    Dialog(
        // Back on the lock screen sends the app to the background instead of revealing it.
        onDismissRequest = { activity?.moveTaskToBack(true) },
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
            // Swallow every touch so nothing underneath can be used while locked.
            .clickable(interactionSource = interaction, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 32.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 6.dp,
                modifier = Modifier.size(96.dp)
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_telenest_logo),
                    contentDescription = null,
                    modifier = Modifier.padding(18.dp)
                )
            }
            Spacer(Modifier.height(28.dp))
            Text(
                text = stringResource(R.string.app_lock_locked_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.app_lock_locked_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(36.dp))
            if (hasBiometric) {
                Button(
                    onClick = { promptFingerprint() },
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = ButtonDefaults.ContentPadding,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Icon(Icons.Default.Fingerprint, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(10.dp))
                    Text(stringResource(R.string.app_lock_use_fingerprint), style = MaterialTheme.typography.titleSmall)
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { promptPin() },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Icon(Icons.Default.Pin, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(10.dp))
                    Text(stringResource(R.string.app_lock_use_pin), style = MaterialTheme.typography.titleSmall)
                }
            } else {
                Button(
                    onClick = { promptPin() },
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = ButtonDefaults.ContentPadding,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(15.dp))
                    }
                    Spacer(Modifier.size(10.dp))
                    Text(stringResource(R.string.app_lock_unlock_button), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
    }
}
