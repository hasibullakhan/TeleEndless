package com.awd.teledrive.ui.screens.preview

import com.awd.teledrive.data.repository.previewFileAt
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.ZoomInMap
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import com.awd.teledrive.R
import com.awd.teledrive.core.FileSharingHelper
import com.awd.teledrive.data.model.TransferInfo
import com.awd.teledrive.domain.model.DriveItem
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.luminance
import coil.request.ImageRequest
import coil.size.Precision
import com.awd.teledrive.ui.screens.common.MediaViewerScaffold
import com.awd.teledrive.ui.screens.common.ViewerAction
import com.awd.teledrive.ui.screens.common.ViewerError
import com.awd.teledrive.ui.screens.common.ViewerImagePage
import com.awd.teledrive.ui.screens.common.ViewerPageState
import com.awd.teledrive.ui.screens.common.ViewerProgress
import com.awd.teledrive.ui.screens.common.ViewerVideoPage
import com.awd.teledrive.ui.screens.common.rememberThumbnailRequest
import java.io.File
import kotlin.math.log10
import kotlin.math.pow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreviewScreen(
    onBack: () -> Unit,
    onOpenPlayer: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit,
    viewModel: PreviewViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val transfers by viewModel.transfers.collectAsState()
    val decryptedPaths by viewModel.decryptedPaths.collectAsState()
    val emptyFilePaths by viewModel.emptyFilePaths.collectAsState()
    val isDecrypting by viewModel.isDecrypting.collectAsState()
    val isOpening by viewModel.isOpening.collectAsState()
    val previewLoading by viewModel.previewLoading.collectAsState()
    val previewErrors by viewModel.previewErrors.collectAsState()
    val joins by viewModel.joins.collectAsState()
    
    if (items.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    } else {
        val initialPage = remember { viewModel.getInitialIndex().coerceIn(items.indices) }
        val pagerState = rememberPagerState(initialPage = initialPage) { items.size }

        // Sync pager with items list to prevent jumping when list updates
        LaunchedEffect(items) {
            if (items.isNotEmpty()) {
                val currentFileId = previewFileAt(items, pagerState.currentPage)?.id
                if (currentFileId != null) {
                    val newIndex = items.indexOfFirst { it.id == currentFileId }
                    if (newIndex != -1 && newIndex != pagerState.currentPage) {
                        pagerState.scrollToPage(newIndex)
                    }
                }
            }
        }

        PreviewPager(
            items = items,
            folders = folders,
            transfers = transfers,
            decryptedPaths = decryptedPaths,
            emptyFilePaths = emptyFilePaths,
            isDecrypting = isDecrypting,
            isOpening = isOpening,
            previewLoading = previewLoading,
            previewErrors = previewErrors,
            pagerState = pagerState,
            onBack = onBack,
            onOpenPlayer = onOpenPlayer,
            onOpenPdf = onOpenPdf,
            onOpenText = onOpenText,
            onToggleStarred = viewModel::toggleStarred,
            onSaveToDevice = viewModel::saveToDevice,
            onAutoDownload = viewModel::autoDownloadForPreview,
            onLoadFile = viewModel::downloadForPreview,
            onDeleteItem = { file ->
                com.awd.teledrive.core.CrashLog.record("delete Preview pager size=${items.size} index=${pagerState.currentPage}")
                viewModel.deleteItem(file)
                onBack()
            },
            onMoveItem = viewModel::moveItem,
            isGalleryMode = viewModel.isGalleryMode,
            openSplitStream = { f -> viewModel.openSplitStream(f) },
            joins = joins.mapValues { (_, j) -> SplitJoin(j.progress, j.path, j.error) },
            onJoin = viewModel::joinForOpen,
            onCancelJoin = viewModel::cancelJoin
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreviewPager(
    items: List<DriveItem.File>,
    folders: List<DriveItem.Folder>,
    transfers: Map<String, TransferInfo>,
    decryptedPaths: Map<Long, String>,
    emptyFilePaths: Map<Long, String> = emptyMap(),
    isDecrypting: Map<Long, Boolean>,
    isOpening: Map<Long, Boolean>,
    previewLoading: Map<Long, Boolean> = emptyMap(),
    previewErrors: Map<Long, String> = emptyMap(),
    pagerState: PagerState,
    onBack: () -> Unit,
    onOpenPlayer: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit,
    onToggleStarred: (DriveItem.File) -> Unit,
    onSaveToDevice: (DriveItem.File) -> Unit,
    onAutoDownload: (DriveItem.File) -> Unit,
    onLoadFile: (DriveItem.File) -> Unit,
    onDeleteItem: (DriveItem.File) -> Unit,
    onMoveItem: (DriveItem.File, Long) -> Unit,
    /** Gallery backups: no star, move or trash (they live outside Drive and are never deleted here). */
    isGalleryMode: Boolean = false,
    /** Opens a big video stored in several parts as one stream for the built-in player. */
    openSplitStream: (suspend (DriveItem.File) -> String?)? = null,
    /** Big files in parts joined into one file on the phone (to open, share or "open with"). */
    joins: Map<Long, SplitJoin> = emptyMap(),
    onJoin: (DriveItem.File) -> Unit = {},
    onCancelJoin: (DriveItem.File) -> Unit = {}
) {
    val context = LocalContext.current
    
    var showInfoDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember(previewFileAt(items, pagerState.currentPage)?.uniqueKey) { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }

    // Observe settledPage (not currentPage + !isScrollInProgress) so swiping to any page
    // reliably triggers auto-download and auto-decryption as soon as the swipe settles.
    LaunchedEffect(pagerState.settledPage, items.size) {
        val settledFile = previewFileAt(items, pagerState.settledPage)
        if (settledFile != null) {
            onAutoDownload(settledFile)
        }
    }

    LaunchedEffect(items.size) {
        if (items.isNotEmpty() && pagerState.currentPage >= items.size) {
            pagerState.scrollToPage(items.size - 1)
        }
    }

    val currentFile = previewFileAt(items, pagerState.currentPage)
    if (showDeleteConfirm && currentFile != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Move to Trash?") },
            text = { Text("\"${currentFile.name}\" will be moved to Trash and kept for 30 days before permanent deletion.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteItem(currentFile)
                    showDeleteConfirm = false
                }) { Text("Move to Trash", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showMoveDialog && currentFile != null) {
        AlertDialog(
            onDismissRequest = { showMoveDialog = false },
            title = { Text(stringResource(R.string.move_to_folder)) },
            text = {
                Column {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.root_storage)) },
                        leadingContent = { Icon(Icons.Default.Home, null, tint = MaterialTheme.colorScheme.primary) },
                        modifier = Modifier.clickable {
                            onMoveItem(currentFile, 0L)
                            showMoveDialog = false
                        }
                    )
                    HorizontalDivider()

                    if (folders.isEmpty()) {
                        Text(stringResource(R.string.no_folders_found), modifier = Modifier.padding(16.dp))
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                            items(folders) { folder ->
                                if (folder.telegramChatId != currentFile.parentChatId) {
                                    ListItem(
                                        headlineContent = { Text(folder.name) },
                                        leadingContent = { Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary) },
                                        modifier = Modifier.clickable {
                                            onMoveItem(currentFile, folder.telegramChatId)
                                            showMoveDialog = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showMoveDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    MediaViewerScaffold(
        count = items.size,
        initialPage = pagerState.currentPage,
        pagerState = pagerState,
        keyOf = { previewFileAt(items, it)?.uniqueKey ?: "removed_$it" },
        titleOf = { previewFileAt(items, it)?.name.orEmpty() },
        onBack = onBack,
        actions = { page ->
            val file = previewFileAt(items, page) ?: return@MediaViewerScaffold
            val bigFile = file.isSplit && file.totalParts > 1
            val isEmptyZero = !file.isEncrypted && file.size == 0L && !file.isSplit
            val shown = when {
                bigFile -> joins[file.id]?.path ?: file.localPath
                file.isEncrypted -> decryptedPaths[file.id]
                isEmptyZero -> emptyFilePaths[file.id]
                else -> file.localPath
            }
            if (file.localPath != null || isEmptyZero || (bigFile && !file.splitIncomplete && !file.isSplitUploadPending)) {
                ViewerAction(Icons.Default.DownloadForOffline, stringResource(R.string.save_success)) {
                    onSaveToDevice(file)
                }
                if (shown != null) {
                    ViewerAction(Icons.Default.Share, stringResource(R.string.share)) {
                        FileSharingHelper.shareFile(context, shown, file.mimeType)
                    }
                }
            }
            var showMenu by remember { mutableStateOf(false) }
            Box {
                ViewerAction(Icons.Default.MoreVert, stringResource(R.string.info)) { showMenu = true }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    if (!isGalleryMode) DropdownMenuItem(
                        text = { Text(if (file.isStarred) stringResource(R.string.remove_star) else stringResource(R.string.add_star)) },
                        onClick = { onToggleStarred(file); showMenu = false },
                        leadingIcon = {
                            Icon(
                                if (file.isStarred) Icons.Default.Star else Icons.Outlined.StarOutline,
                                null,
                                tint = if (file.isStarred) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    )
                    if (shown != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.open_with_other)) },
                            onClick = {
                                FileSharingHelper.openFileExternally(context, shown, file.mimeType)
                                showMenu = false
                            },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.info)) },
                        onClick = { showInfoDialog = true; showMenu = false },
                        leadingIcon = { Icon(Icons.Default.Info, null) }
                    )
                    if (!isGalleryMode) DropdownMenuItem(
                        text = { Text("Move to Trash") },
                        onClick = { showDeleteConfirm = true; showMenu = false },
                        leadingIcon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) }
                    )
                }
            }
        }
    ) { pageIndex, state ->
        val file = previewFileAt(items, pageIndex) ?: return@MediaViewerScaffold
        // A stored file id can belong to another file after an app restart: only accept an id match
        // whose transfer has no unique id of its own yet, or the same one.
        val transfer = transfers[file.remoteUniqueId] ?: transfers.values.find {
            it.fileId == file.telegramFileId && (it.remoteUniqueId == file.remoteUniqueId ||
                it.remoteUniqueId.startsWith("prev_") || it.remoteUniqueId.toLongOrNull() != null)
        }

        // An encrypted file's localPath is scrambled bytes: wait for the decrypted copy.
        // An unencrypted 0-byte [EMPTY0] file uses a true 0-byte materialized cache file.
        val isEmptyZero = !file.isEncrypted && file.size == 0L && !file.isSplit
        val validLocalPath = file.localPath?.takeIf { File(it).isFile }
        val displayPath = when {
            file.isEncrypted -> decryptedPaths[file.id]?.takeIf { File(it).isFile }
            isEmptyZero -> emptyFilePaths[file.id]?.takeIf { File(it).isFile }
            else -> validLocalPath
        }

        val decrypting = isDecrypting[file.id] ?: false
        val opening = isOpening[file.id] ?: false
        val loadingPreview = previewLoading[file.id] ?: false
        val transferFailed = transfer?.status?.startsWith(com.awd.teledrive.data.repository.TransferRepository.Status.FAILED) == true
        val previewError = previewErrors[file.id] ?: if (transferFailed) {
            transfer?.status?.removePrefix(com.awd.teledrive.data.repository.TransferRepository.Status.FAILED)?.removePrefix(":")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: stringResource(R.string.gallery_viewer_failed)
        } else null
        val isImage = file.mimeType.startsWith("image/")
        val isVideo = file.mimeType.startsWith("video/")

        val isAudio = file.mimeType.startsWith("audio/")
        when {
            file.isSplit && file.totalParts > 1 && file.splitIncomplete ->
                ViewerDarkTheme { SplitIncompletePage(file, onDelete = { showDeleteConfirm = true }) }
            file.isSplit && file.totalParts > 1 && file.isSplitUploadPending ->
                ViewerDarkTheme { SplitMessagePage(file, stringResource(R.string.split_uploading_desc)) }
            file.isSplit && file.totalParts > 1 && !file.isEncrypted && (isVideo || isAudio) && openSplitStream != null ->
                SplitVideoPage(file = file, state = state, openStream = openSplitStream)
            file.isSplit && file.totalParts > 1 -> ViewerDarkTheme {
                SplitJoinPage(
                    file = file,
                    join = joins[file.id],
                    onJoin = { onJoin(file) },
                    onCancel = { onCancelJoin(file) },
                    onOpen = { path ->
                        val mime = file.mimeType
                        when {
                            mime.startsWith("video/") || mime.startsWith("audio/") -> onOpenPlayer(path)
                            mime == "application/pdf" -> onOpenPdf(path)
                            mime.startsWith("text/") || mime == "application/json" || mime.endsWith("/xml") -> onOpenText(path)
                            else -> FileSharingHelper.openFileExternally(context, path, mime)
                        }
                    }
                )
            }
            file.isSplit -> ViewerDarkTheme { SplitFilePreviewPlaceholder(file) }
            (isImage || isVideo) && !isEmptyZero -> DriveMediaPage(
                file = file,
                state = state,
                displayPath = displayPath,
                transfer = transfer,
                isDecrypting = decrypting,
                isOpening = opening,
                isLoadingPreview = loadingPreview,
                errorMessage = previewError,
                onLoadFile = { onLoadFile(file) }
            )
            else -> ViewerDarkTheme {
                PreviewContent(
                    file = file,
                    displayPath = displayPath,
                    transfer = transfer,
                    isDecrypting = decrypting,
                    isOpening = opening,
                    isLoadingPreview = loadingPreview,
                    errorMessage = previewError,
                    onOpenPlayer = onOpenPlayer,
                    onOpenPdf = onOpenPdf,
                    onOpenText = onOpenText,
                    isZoomEnabled = false,
                    onLoadFile = { onLoadFile(file) }
                )
            }
        }
    }

    if (showInfoDialog && currentFile != null) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = { Text(stringResource(R.string.file_info)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.name_label, currentFile.name), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.size_label, formatSize(currentFile.size)), style = MaterialTheme.typography.bodyMedium)
                    if (currentFile.isSplit && currentFile.totalParts > 1) {
                        Text(
                            if (currentFile.splitIncomplete) stringResource(R.string.split_incomplete_n, currentFile.splitPartsPresent, currentFile.totalParts)
                            else stringResource(R.string.split_parts_info, currentFile.totalParts),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (currentFile.splitIncomplete) MaterialTheme.colorScheme.error else Color.Unspecified
                        )
                    }
                    Text(stringResource(R.string.type_label, currentFile.mimeType), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(
                            R.string.status_label,
                            if (currentFile.localPath != null) stringResource(R.string.available_offline) else stringResource(R.string.cloud_only)
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) { Text(stringResource(R.string.close)) }
            }
        )
    }
}

/** Readable colours for file pages (PDF, audio, other files) on the viewer's black screen. */
@Composable
private fun ViewerDarkTheme(content: @Composable () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val scheme = remember(primary) {
        darkColorScheme(
            primary = if (primary.luminance() < 0.25f) Color.White else primary,
            onPrimary = if (primary.luminance() < 0.25f) Color.Black else Color.White,
            secondary = Color(0xFFB7C4D8),
            tertiary = Color(0xFFFFC107),
            background = Color.Black,
            surface = Color(0xFF171D27),
            onSurface = Color(0xFFE5EBF5),
            onSurfaceVariant = Color(0xFFB7C4D8)
        )
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.fillMaxSize().background(Color.Black).padding(top = 72.dp)) { content() }
        }
    }
}

/**
 * A big video stored in several parts, played in the built-in player straight from Telegram: only
 * the bytes the player asks for are downloaded, the parts are never joined on the phone.
 */
@Composable
private fun SplitVideoPage(
    file: DriveItem.File,
    state: ViewerPageState,
    openStream: suspend (DriveItem.File) -> String?
) {
    var uri by remember(file.id) { mutableStateOf<String?>(null) }
    var failed by remember(file.id) { mutableStateOf(false) }
    var loading by remember(file.id) { mutableStateOf(false) }
    var retry by remember(file.id) { mutableStateOf(0) }
    LaunchedEffect(file.id, state.isCurrent, retry) {
        if (state.isCurrent && uri == null && !failed) {
            loading = true
            val opened = runCatching { openStream(file) }.getOrNull()
            if (opened == null) failed = true else uri = opened
            loading = false
        }
    }
    val poster: @Composable BoxScope.() -> Unit = {
        val thumb = rememberThumbnailRequest(file, "grid")
        if (thumb != null) {
            AsyncImage(model = thumb, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            val (icon, color) = getFileIconAndColor(file)
            Icon(icon, null, tint = color.copy(alpha = 0.4f), modifier = Modifier.align(Alignment.Center).size(96.dp))
        }
    }
    ViewerVideoPage(
        state = state,
        source = uri,
        canPlay = uri != null && !loading,
        onPlayError = { uri = null; failed = true },
        poster = poster,
        overlay = {
            when {
                loading -> ViewerProgress(progress = null, label = stringResource(R.string.split_stream_preparing))
                failed -> ViewerError(stringResource(R.string.split_stream_failed), onRetry = { failed = false; retry++ })
            }
        }
    )
}

/**
 * A Drive photo or video in the full-screen viewer: the grid's preview at once, the full picture
 * (or inline video) once the file is on this phone (and decrypted, for an encrypted file).
 */
@Composable
private fun DriveMediaPage(
    file: DriveItem.File,
    state: ViewerPageState,
    displayPath: String?,
    transfer: TransferInfo?,
    isDecrypting: Boolean,
    isOpening: Boolean,
    isLoadingPreview: Boolean = false,
    errorMessage: String? = null,
    onLoadFile: () -> Unit
) {
    val context = LocalContext.current
    var failed by remember(file.id, displayPath) { mutableStateOf(false) }
    val isTransferring = transfer != null && (
        transfer.status == com.awd.teledrive.data.repository.TransferRepository.Status.DOWNLOADING ||
            transfer.status == com.awd.teledrive.data.repository.TransferRepository.Status.UPLOADING
        )
    val hasValidLocal = file.localPath?.let { File(it).isFile } == true
    val waitingForDecryption = file.isEncrypted && hasValidLocal && displayPath == null && errorMessage == null
    val hasError = failed || errorMessage != null
    val busy = isTransferring || isDecrypting || isOpening || isLoadingPreview || waitingForDecryption || (displayPath == null && !hasError)
    val overlay: @Composable BoxScope.() -> Unit = {
        when {
            hasError && displayPath == null -> ViewerError(
                errorMessage ?: stringResource(R.string.gallery_viewer_failed),
                onRetry = { failed = false; onLoadFile() }
            )
            failed -> ViewerError(
                stringResource(R.string.gallery_viewer_failed),
                onRetry = { failed = false; onLoadFile() }
            )
            displayPath == null -> ViewerProgress(
                progress = if (isTransferring) transfer?.progress else null,
                label = when {
                    isDecrypting || waitingForDecryption -> stringResource(R.string.decrypting)
                    isOpening -> stringResource(R.string.preparing_media)
                    isTransferring -> stringResource(R.string.loading_percentage, ((transfer?.progress ?: 0f) * 100).toInt())
                    else -> stringResource(R.string.loading)
                }
            )
        }
    }
    val poster: @Composable BoxScope.() -> Unit = {
        val thumb = rememberThumbnailRequest(file, "grid")
        if (thumb != null) {
            AsyncImage(model = thumb, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            val (icon, color) = getFileIconAndColor(file)
            Icon(icon, null, tint = color.copy(alpha = 0.4f), modifier = Modifier.align(Alignment.Center).size(96.dp))
        }
    }
    if (file.mimeType.startsWith("video/")) {
        ViewerVideoPage(
            state = state,
            source = displayPath,
            canPlay = displayPath != null && !busy && !hasError,
            autoPlay = true,
            onNeedSource = onLoadFile,
            onPlayError = { failed = true },
            poster = poster,
            overlay = overlay
        )
    } else {
        ViewerImagePage(state = state, poster = poster, overlay = overlay) {
            if (displayPath != null) {
                val request = remember(displayPath) {
                    ImageRequest.Builder(context)
                        .data(File(displayPath))
                        .size(2048)
                        .precision(Precision.INEXACT)
                        .crossfade(150)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = file.name,
                    contentScale = ContentScale.Fit,
                    onError = { failed = true },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
fun PreviewContent(
    file: DriveItem.File,
    displayPath: String?,
    transfer: TransferInfo?,
    isDecrypting: Boolean,
    isOpening: Boolean,
    isLoadingPreview: Boolean = false,
    errorMessage: String? = null,
    onOpenPlayer: (String) -> Unit,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String) -> Unit,
    isZoomEnabled: Boolean,
    onLoadFile: () -> Unit
) {
    val context = LocalContext.current
    val isImage = file.mimeType.startsWith("image/")
    
    // Explicitly track if the media is currently being decoded/rendered by Coil
    var isMediaRendering by remember(displayPath) { mutableStateOf(false) }
    
    // Check for waiting-for-decryption state to avoid blank screen
    val hasValidLocal = file.localPath?.let { File(it).isFile } == true
    val isWaitingForDecryption = file.isEncrypted && hasValidLocal && displayPath == null && errorMessage == null
    
    val isTransferring = transfer != null && (transfer.status == com.awd.teledrive.data.repository.TransferRepository.Status.DOWNLOADING || transfer.status == com.awd.teledrive.data.repository.TransferRepository.Status.UPLOADING)
    
    // Auto-loading: treat any unloaded file without an error as actively loading so no manual Load/Decrypt gate is shown.
    val isLoading = isTransferring || isDecrypting || isOpening || isLoadingPreview || isMediaRendering || isWaitingForDecryption || (displayPath == null && errorMessage == null)
    
    var scale by remember(file.id, isZoomEnabled) { mutableStateOf(1f) }
    var offset by remember(file.id, isZoomEnabled) { mutableStateOf(Offset.Zero) }

    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black), // Background black for focus
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = if (isImage && isZoomEnabled) {
                Modifier.fillMaxSize()
                    .pointerInput(file.id) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 5f)
                            if (scale > 1f) {
                                offset += pan
                            } else {
                                offset = Offset.Zero
                            }
                        }
                    }
            } else Modifier.padding(24.dp)
        ) {
            val (icon, color) = getFileIconAndColor(file)
            Box(
                contentAlignment = Alignment.Center, 
                modifier = if (isImage) {
                    Modifier.weight(1f).fillMaxWidth()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y
                        )
                } else {
                    Modifier.size(280.dp)
                        .background(color.copy(alpha = 0.1f), MaterialTheme.shapes.medium)
                }
            ) {
                androidx.compose.animation.Crossfade(targetState = displayPath, label = "PreviewCrossfade") { path ->
                    if (path != null && (file.size > 0L || file.isEncrypted)) {
                        AsyncImage(
                            model = path,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            onLoading = { isMediaRendering = true },
                            onSuccess = { isMediaRendering = false },
                            onError = { isMediaRendering = false }
                        )
                    } else {
                        val thumbnailModel = file.thumbnailPath
                        if (thumbnailModel != null) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(if (isImage) 120.dp else 160.dp),
                                    tint = color.copy(alpha = 0.3f)
                                )
                                AsyncImage(
                                    model = thumbnailModel,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Fit
                                )
                            }
                        } else {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(if (isImage) 120.dp else 160.dp),
                                tint = color.copy(alpha = 0.3f)
                            )
                        }
                    }
                }
                
                // Centered Loading Overlay
                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            if (isTransferring && (transfer?.progress ?: 0f) > 0f && !isDecrypting && !isOpening && !isMediaRendering && !isWaitingForDecryption) {
                                CircularProgressIndicator(
                                    progress = { transfer?.progress ?: 0f },
                                    modifier = Modifier.size(if (isImage) 80.dp else 120.dp),
                                    strokeWidth = 6.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(if (isImage) 80.dp else 120.dp),
                                    strokeWidth = 6.dp,
                                    color = if (isDecrypting || isWaitingForDecryption) MaterialTheme.colorScheme.secondary
                                    else if (isOpening || isMediaRendering) MaterialTheme.colorScheme.tertiary
                                    else MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            val statusText = when {
                                isDecrypting || isWaitingForDecryption -> stringResource(R.string.decrypting)
                                isOpening || isMediaRendering -> stringResource(R.string.preparing_media)
                                isTransferring -> stringResource(R.string.loading_percentage, (transfer?.progress?.times(100))?.toInt() ?: 0)
                                else -> stringResource(R.string.loading)
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                        }
                    }
                }
            }
            
            if (!isImage) {
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                
                if (displayPath == null && errorMessage != null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        FilledTonalButton(
                            onClick = onLoadFile,
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Text(stringResource(R.string.gallery_viewer_try_again))
                        }
                    }
                } else if (displayPath == null) {
                    Text(
                        text = when {
                            isDecrypting || isWaitingForDecryption -> stringResource(R.string.decrypting)
                            isOpening -> stringResource(R.string.preparing_media)
                            isTransferring -> stringResource(R.string.loading_percentage, (transfer?.progress?.times(100))?.toInt() ?: 0)
                            else -> stringResource(R.string.loading)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        text = file.mimeType,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                
                Spacer(modifier = Modifier.height(48.dp))
                
                if (displayPath != null) {
                    val isInternalSupported = file.mimeType.startsWith("video/") || 
                                              file.mimeType.startsWith("audio/") || 
                                              file.mimeType == "application/pdf" ||
                                              file.mimeType == "text/plain"
                    
                    if (isInternalSupported) {
                        Button(
                            onClick = {
                                when {
                                    file.mimeType.startsWith("video/") || file.mimeType.startsWith("audio/") -> {
                                        onOpenPlayer(displayPath)
                                    }
                                    file.mimeType == "application/pdf" -> {
                                        onOpenPdf(displayPath)
                                    }
                                    file.mimeType == "text/plain" -> {
                                        onOpenText(displayPath)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.open_media))
                        }
                    } else {
                        Button(
                            onClick = {
                                try {
                                    FileSharingHelper.openFileExternally(context, displayPath, file.mimeType)
                                } catch (e: Exception) {
                                    Toast.makeText(context, context.getString(R.string.err_open_file), Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.open_with_other))
                        }
                    }
                }
            } else if (displayPath == null) {
                if (errorMessage != null) {
                    FilledTonalButton(
                        onClick = onLoadFile,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.padding(bottom = 16.dp)
                    ) {
                        Text(stringResource(R.string.gallery_viewer_try_again))
                    }
                } else {
                    Text(
                        text = when {
                            isDecrypting || isWaitingForDecryption -> stringResource(R.string.decrypting)
                            isOpening -> stringResource(R.string.preparing_media)
                            isTransferring -> "${(transfer?.progress?.times(100))?.toInt() ?: 0}%"
                            else -> stringResource(R.string.loading)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }
            }
        }
    }
}

/** Joining progress of a big file in parts (see PreviewViewModel.JoinState). */
data class SplitJoin(val progress: Float, val path: String?, val error: String?)

/** A big file where a part never arrived in Telegram: it cannot be opened, only deleted and uploaded again. */
@Composable
private fun SplitIncompletePage(file: DriveItem.File, onDelete: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Warning, null, modifier = Modifier.size(96.dp), tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
            Spacer(modifier = Modifier.height(20.dp))
            Text(stringResource(R.string.split_incomplete_title), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                stringResource(R.string.split_incomplete_n, file.splitPartsPresent, file.totalParts),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                stringResource(R.string.split_incomplete_desc),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(20.dp))
            FilledTonalButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, null)
                Spacer(modifier = Modifier.size(8.dp))
                Text(stringResource(R.string.delete))
            }
        }
    }
}

@Composable
private fun SplitMessagePage(file: DriveItem.File, message: String) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val (icon, color) = getFileIconAndColor(file)
            Icon(icon, null, tint = color.copy(alpha = 0.6f), modifier = Modifier.size(96.dp))
            Spacer(modifier = Modifier.height(20.dp))
            Text(formatSize(file.size), style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * A big file in parts that is not streamed (PDF, zip, APK, an encrypted video ...): "Open" joins the
 * parts into one file on this phone, then it opens in the app's viewer or in another app.
 */
@Composable
private fun SplitJoinPage(
    file: DriveItem.File,
    join: SplitJoin?,
    onJoin: () -> Unit,
    onCancel: () -> Unit,
    onOpen: (String) -> Unit
) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val (icon, color) = getFileIconAndColor(file)
            Icon(icon, null, tint = color.copy(alpha = 0.7f), modifier = Modifier.size(96.dp))
            Spacer(modifier = Modifier.height(20.dp))
            Text(formatSize(file.size), style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            when {
                join?.path != null -> {
                    FilledTonalButton(onClick = { onOpen(join.path) }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null)
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(stringResource(R.string.split_join_open))
                    }
                }
                join != null && join.error == null -> {
                    Text(
                        stringResource(R.string.split_join_progress, (join.progress * 100).toInt()),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { join.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(0.7f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                }
                else -> {
                    if (join?.error != null) {
                        Text(
                            join.error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Text(
                        stringResource(R.string.split_join_desc, file.totalParts, formatSize(file.size)),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    FilledTonalButton(onClick = onJoin) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null)
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(stringResource(R.string.split_join_open))
                    }
                }
            }
        }
    }
}

@Composable
fun SplitFilePreviewPlaceholder(file: DriveItem.File) {
    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(120.dp),
                tint = MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.file_too_large),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.split_file_preview_desc, file.totalParts),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.download_to_view_full),
                style = MaterialTheme.typography.bodySmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

private fun formatSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (log10(size.toDouble()) / log10(1000.0)).toInt().coerceIn(0, units.lastIndex)
    return String.format(java.util.Locale.getDefault(), "%.1f %s", size / 1000.0.pow(digitGroups.toDouble()), units[digitGroups])
}

@Composable
private fun getFileIconAndColor(file: DriveItem.File): Pair<ImageVector, Color> {
    return when {
        file.mimeType.startsWith("image/") -> Icons.Default.Image to Color(0xFF4CAF50)
        file.mimeType.startsWith("video/") -> Icons.Default.VideoFile to Color(0xFFE91E63)
        file.mimeType.startsWith("audio/") -> Icons.Default.AudioFile to Color(0xFFFF9800)
        file.mimeType == "application/pdf" -> Icons.Default.PictureAsPdf to Color(0xFFF44336)
        file.mimeType.contains("zip") || file.mimeType.contains("rar") || file.mimeType.contains("7z") -> Icons.Default.FolderZip to Color(0xFF9C27B0)
        file.mimeType.contains("text/") -> Icons.AutoMirrored.Filled.Article to Color(0xFF607D8B)
        file.mimeType.contains("android.package-archive") -> Icons.Default.Android to Color(0xFF3DDC84)
        else -> Icons.AutoMirrored.Filled.InsertDriveFile to MaterialTheme.colorScheme.onSurfaceVariant
    }
}
