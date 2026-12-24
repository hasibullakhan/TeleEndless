package com.awd.teledrive.ui.screens.vault

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import com.awd.teledrive.R
import com.awd.teledrive.ui.screens.common.MediaViewerScaffold
import com.awd.teledrive.ui.screens.common.ViewerError
import com.awd.teledrive.ui.screens.common.ViewerImagePage
import com.awd.teledrive.ui.screens.common.ViewerPageState
import com.awd.teledrive.ui.screens.common.ViewerProgress
import com.awd.teledrive.ui.screens.common.ViewerVideoPage
import com.awd.teledrive.vault.VaultEntry
import com.awd.teledrive.vault.VaultManager
import kotlinx.coroutines.launch
import java.io.File

/**
 * The Vault's full-screen viewer for photos and videos: the same look as the Gallery and Drive
 * viewers, swipe between the pictures and videos of the folder. Shown in its own secure window
 * (no screenshots, nothing in the recent apps preview). A file is decrypted to the Vault's private
 * temp folder when its page is on screen (videos after a tap on play when swiped to); decrypted
 * pictures never go into Coil's caches.
 */
@Composable
internal fun VaultMediaViewer(
    files: List<VaultEntry.File>,
    startId: String,
    manager: VaultManager,
    thumbCache: SnapshotStateMap<String, ImageBitmap>,
    onClose: () -> Unit
) {
    val scope = rememberCoroutineScope()
    // Decrypted copies of this viewer session (id -> file), and the ones being decrypted now.
    val opened = remember { mutableStateMapOf<String, File>() }
    val running = remember { mutableStateMapOf<String, Boolean>() }
    val failed = remember { mutableStateMapOf<String, Boolean>() }
    fun open(file: VaultEntry.File) {
        if (opened.containsKey(file.id) || running[file.id] == true) return
        failed.remove(file.id)
        running[file.id] = true
        scope.launch {
            val result = runCatching { manager.openFile(file) }.getOrNull()
            running.remove(file.id)
            if (result != null) opened[file.id] = result else failed[file.id] = true
        }
    }
    val startIndex = remember(files) { files.indexOfFirst { it.id == startId }.coerceAtLeast(0) }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        MediaViewerScaffold(
            count = files.size,
            initialPage = startIndex,
            keyOf = { files.getOrNull(it)?.let { f -> "v_${f.id}" } ?: "removed_$it" },
            titleOf = { files.getOrNull(it)?.name.orEmpty() },
            onBack = onClose
        ) { page, state ->
            val file = files.getOrNull(page) ?: return@MediaViewerScaffold
            VaultViewerPage(
                file = file,
                state = state,
                decrypted = opened[file.id],
                isOpening = running[file.id] == true,
                isFailed = failed[file.id] == true,
                manager = manager,
                thumbCache = thumbCache,
                onOpen = { open(file) },
                onPlayFailed = {
                    opened.remove(file.id)
                    failed[file.id] = true
                }
            )
        }
    }
}

@Composable
private fun VaultViewerPage(
    file: VaultEntry.File,
    state: ViewerPageState,
    decrypted: File?,
    isOpening: Boolean,
    isFailed: Boolean,
    manager: VaultManager,
    thumbCache: SnapshotStateMap<String, ImageBitmap>,
    onOpen: () -> Unit,
    onPlayFailed: () -> Unit
) {
    val context = LocalContext.current
    // Pictures open as soon as they are on screen; a video only when it is the one tapped (first
    // page shown) or after a tap on play, so swiping never decrypts big videos by itself.
    var wanted by remember(file.id) { mutableStateOf(!file.isVideo || state.isCurrent) }
    LaunchedEffect(file.id, state.isCurrent, wanted) {
        if (state.isCurrent && wanted && decrypted == null && !isFailed) onOpen()
    }
    val thumb = rememberVaultThumb(file, manager, thumbCache)
    val poster: @Composable BoxScope.() -> Unit = {
        if (thumb != null) {
            Image(thumb, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            val (icon, color) = iconAndColor(file.mime, file.name, folder = false)
            Icon(icon, contentDescription = null, tint = color.copy(alpha = 0.5f), modifier = Modifier.align(Alignment.Center).size(96.dp))
        }
    }
    val overlay: @Composable BoxScope.() -> Unit = {
        when {
            isOpening -> ViewerProgress(null, stringResource(R.string.vault_opening))
            isFailed -> ViewerError(stringResource(R.string.gallery_viewer_failed), onRetry = { wanted = true; onOpen() })
        }
    }
    if (file.isVideo) {
        ViewerVideoPage(
            state = state,
            source = decrypted?.absolutePath,
            canPlay = !isOpening && !isFailed,
            onNeedSource = { wanted = true; onOpen() },
            onPlayError = onPlayFailed,
            poster = poster,
            overlay = overlay
        )
    } else {
        ViewerImagePage(state = state, poster = poster, overlay = overlay) {
            if (decrypted != null) {
                val request = remember(decrypted) {
                    ImageRequest.Builder(context)
                        .data(decrypted)
                        .size(2048)
                        .precision(Precision.INEXACT)
                        .diskCachePolicy(CachePolicy.DISABLED)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .crossfade(150)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = file.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
