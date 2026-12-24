package com.awd.teledrive.ui.screens.gallery

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import com.awd.teledrive.R
import com.awd.teledrive.ui.screens.common.MediaViewerScaffold
import com.awd.teledrive.ui.screens.common.ViewerAction
import com.awd.teledrive.ui.screens.common.ViewerError
import com.awd.teledrive.ui.screens.common.ViewerImagePage
import com.awd.teledrive.ui.screens.common.ViewerPageState
import com.awd.teledrive.ui.screens.common.ViewerProgress
import com.awd.teledrive.ui.screens.common.ViewerVideoPage
import java.io.File

/**
 * Full-screen Gallery viewer. Swipes through exactly the items of the grid, in the grid's order.
 * A photo/video that is on this phone is shown straight from the phone (no download, full
 * quality); only cloud-only items are downloaded. Pictures fill the screen's width.
 */
@Composable
fun GalleryViewerScreen(
    items: List<GalleryItemUi>,
    startKey: String,
    viewModel: GalleryViewModel,
    onBack: () -> Unit
) {
    val startIndex = remember(items) { items.indexOfFirst { it.key == startKey }.coerceAtLeast(0) }
    val restore by viewModel.restore.collectAsState()
    val favoriteShas by viewModel.favoriteShas.collectAsState()
    var infoItem by remember { mutableStateOf<GalleryItemUi?>(null) }
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.favoriteEvents.collect { (made, n) ->
            val text = when {
                n == 0 -> context.getString(R.string.gallery_favorite_failed)
                made -> context.resources.getQuantityString(R.plurals.gallery_favorited_n, n, n)
                else -> context.resources.getQuantityString(R.plurals.gallery_unfavorited_n, n, n)
            }
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    MediaViewerScaffold(
        count = items.size,
        initialPage = startIndex,
        keyOf = { items.getOrNull(it)?.key ?: "removed_$it" },
        titleOf = { items.getOrNull(it)?.displayName.orEmpty() },
        onBack = onBack,
        actions = { page ->
            val item = items.getOrNull(page)
            val favorite = item != null && GalleryViewModel.shaOf(item)?.lowercase()?.let { it in favoriteShas } == true
            ViewerAction(
                if (favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                stringResource(if (favorite) R.string.gallery_favorite_remove else R.string.gallery_favorite_add)
            ) { item?.let { viewModel.setFavorite(listOf(it), !favorite) } }
            ViewerAction(Icons.Outlined.Info, stringResource(R.string.viewer_info)) { infoItem = item }
        }
    ) { page, state ->
        val item = items.getOrNull(page) ?: return@MediaViewerScaffold
        ViewerPage(item = item, state = state, viewModel = viewModel)
    }
    RestoreDialog(restore, onDismiss = viewModel::dismissRestore)
    infoItem?.let { GalleryDetailsDialog(it, onDismiss = { infoItem = null }) }
}

@Composable
private fun ViewerPage(
    item: GalleryItemUi,
    state: ViewerPageState,
    viewModel: GalleryViewModel
) {
    val context = LocalContext.current
    val row = (item as? GalleryItemUi.Cloud)?.row
    // The copy on this phone (null once it turned out to be gone: then the cloud copy is used).
    var localFailed by remember(item.key) { mutableStateOf(false) }
    val localUri: Uri? = when (item) {
        is GalleryItemUi.Local -> item.uri
        is GalleryItemUi.Cloud -> item.localUri
    }?.takeIf { !localFailed }
    var downloadedPath by remember(item.key) { mutableStateOf(row?.localPath?.takeIf { File(it).exists() }) }
    var progress by remember(item.key) { mutableStateOf<Float?>(null) }
    var failed by remember(item.key) { mutableStateOf(false) }
    // Photos are fetched as soon as they are on screen; videos only after a tap on play (data).
    var wantDownload by remember(item.key) { mutableStateOf(!item.isVideo) }
    var retryTick by remember(item.key) { mutableIntStateOf(0) }
    val isSplit = row != null && row.partCount > 1
    val needsCloud = localUri == null && downloadedPath == null && row != null && !isSplit

    LaunchedEffect(item.key, state.isCurrent, needsCloud, wantDownload, retryTick) {
        if (!state.isCurrent || !needsCloud || !wantDownload || row == null) return@LaunchedEffect
        failed = false
        progress = 0f
        val path = viewModel.downloadForViewer(row) { p -> progress = p }
        progress = null
        if (path != null) downloadedPath = path else failed = true
    }

    val unavailable = failed || (localUri == null && downloadedPath == null && row == null)
    val overlay: @Composable BoxScope.() -> Unit = {
        PageStatus(progress, unavailable, isSplit, row, viewModel, onRetry = { failed = false; retryTick++ })
    }

    if (item.isVideo) {
        ViewerVideoPage(
            state = state,
            source = localUri?.toString() ?: downloadedPath,
            canPlay = !unavailable && !isSplit && progress == null,
            onNeedSource = { wantDownload = true },
            onPlayError = {
                if (localUri != null && row != null) {
                    localFailed = true // gone from the phone: use the cloud copy
                    wantDownload = true
                } else {
                    failed = true
                }
            },
            poster = { Poster(item, localUri, viewModel) },
            overlay = overlay
        )
    } else {
        ViewerImagePage(state = state, poster = { Poster(item, localUri, viewModel) }, overlay = overlay) {
            val model: Any? = localUri ?: downloadedPath?.let { File(it) }
            if (model != null) {
                val request = remember(model) {
                    ImageRequest.Builder(context)
                        .data(model)
                        .size(2048)
                        .precision(Precision.INEXACT)
                        .crossfade(150)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = item.displayName,
                    contentScale = ContentScale.Fit,
                    onError = {
                        if (localUri != null && row != null) localFailed = true else failed = true
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

/** Download progress, "could not open" with a retry, or the note for a backup stored in parts. */
@Composable
private fun BoxScope.PageStatus(
    progress: Float?,
    unavailable: Boolean,
    isSplit: Boolean,
    row: com.awd.teledrive.gallery.data.GalleryGridRow?,
    viewModel: GalleryViewModel,
    onRetry: () -> Unit
) {
    when {
        progress != null -> ViewerProgress(progress, stringResource(R.string.gallery_viewer_downloading, (progress * 100).toInt()))
        isSplit && row != null -> Column(
            Modifier
                .align(Alignment.Center)
                .padding(32.dp)
                .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.large)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                stringResource(R.string.gallery_split_message, row.partCount),
                color = Color.White,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { viewModel.restoreToPhone(row) }) { Text(stringResource(R.string.gallery_restore_to_phone)) }
        }
        unavailable -> ViewerError(stringResource(R.string.gallery_viewer_failed), onRetry = if (row != null) onRetry else null)
    }
}

/** The quick preview shown at once (and under the full picture while it loads). */
@Composable
private fun Poster(item: GalleryItemUi, localUri: Uri?, viewModel: GalleryViewModel) {
    val context = LocalContext.current
    if (localUri != null) {
        val bitmap by produceState(initialValue = PhoneThumbnails.cached(localUri), localUri) {
            if (value == null) value = PhoneThumbnails.load(context, localUri, item.isVideo)
        }
        val b = bitmap
        if (b != null) {
            val image = remember(b) { b.asImageBitmap() }
            Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        return
    }
    val row = (item as? GalleryItemUi.Cloud)?.row ?: return
    val path by produceState(initialValue = row.thumbnailPath?.takeIf { File(it).exists() }, row.chatId, row.messageId) {
        if (value == null) value = viewModel.thumbnailPath(row)
    }
    val p = path ?: return
    AsyncImage(model = File(p), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
}
