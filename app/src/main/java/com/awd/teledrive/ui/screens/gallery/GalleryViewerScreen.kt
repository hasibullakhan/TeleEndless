package com.awd.teledrive.ui.screens.gallery

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import com.awd.teledrive.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
        return
    }
    val context = LocalContext.current
    val startIndex = remember(items) { items.indexOfFirst { it.key == startKey }.coerceAtLeast(0) }
    val pagerState = rememberPagerState(initialPage = startIndex) { items.size }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    val restore by viewModel.restore.collectAsState()

    SystemBarsForViewer(chromeVisible)

    // One player for the whole viewer: it follows the video page that is on screen.
    val player = remember { ExoPlayer.Builder(context).build() }
    var activeVideoKey by remember { mutableStateOf<String?>(null) }
    var errorKey by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                errorKey = activeVideoKey
                activeVideoKey = null
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { player.pause() }
    val playVideo: (String, String) -> Unit = { key, source ->
        errorKey = null
        player.setMediaItem(MediaItem.fromUri(source))
        player.prepare()
        player.playWhenReady = true
        activeVideoKey = key
    }
    // Swiped to another page: stop the video of the page that left.
    LaunchedEffect(pagerState.settledPage) {
        if (activeVideoKey != null && activeVideoKey != items.getOrNull(pagerState.settledPage)?.key) {
            player.stop()
            player.clearMediaItems()
            activeVideoKey = null
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            pageSpacing = 12.dp,
            key = { items[it].key }
        ) { page ->
            val item = items[page]
            ViewerPage(
                item = item,
                isCurrent = pagerState.settledPage == page,
                viewModel = viewModel,
                player = player,
                isActiveVideo = activeVideoKey == item.key,
                isPlaying = isPlaying && activeVideoKey == item.key,
                playError = errorKey == item.key,
                onPlayErrorHandled = { if (errorKey == item.key) errorKey = null },
                chromeVisible = chromeVisible,
                onPlay = { source -> playVideo(item.key, source) },
                onTap = { chromeVisible = !chromeVisible }
            )
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            val current = items.getOrNull(pagerState.currentPage)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        current?.displayName.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${pagerState.currentPage + 1} / ${items.size}",
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
    RestoreDialog(restore, onDismiss = viewModel::dismissRestore)
}

@Composable
private fun ViewerPage(
    item: GalleryItemUi,
    isCurrent: Boolean,
    viewModel: GalleryViewModel,
    player: ExoPlayer,
    isActiveVideo: Boolean,
    isPlaying: Boolean,
    playError: Boolean,
    onPlayErrorHandled: () -> Unit,
    chromeVisible: Boolean,
    onPlay: (String) -> Unit,
    onTap: () -> Unit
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

    LaunchedEffect(item.key, isCurrent, needsCloud, wantDownload, retryTick) {
        if (!isCurrent || !needsCloud || !wantDownload || row == null) return@LaunchedEffect
        failed = false
        progress = 0f
        val path = viewModel.downloadForViewer(row) { p -> progress = p }
        progress = null
        if (path != null) downloadedPath = path else failed = true
    }

    // A video plays by itself when it needs no download.
    val videoSource = localUri?.toString() ?: downloadedPath
    LaunchedEffect(item.key, isCurrent, videoSource) {
        if (item.isVideo && isCurrent && videoSource != null && !isActiveVideo) onPlay(videoSource)
    }
    LaunchedEffect(playError) {
        if (!playError) return@LaunchedEffect
        if (localUri != null && row != null) {
            localFailed = true // gone from the phone: use the cloud copy
            wantDownload = true
        } else {
            failed = true
        }
        onPlayErrorHandled()
    }

    val unavailable = failed || (localUri == null && downloadedPath == null && row == null)

    if (item.isVideo) {
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(item.key) { detectTapGestures(onTap = { onTap() }) }
        ) {
            if (isActiveVideo) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            setBackgroundColor(android.graphics.Color.BLACK)
                        }
                    },
                    update = { view -> view.player = player },
                    onRelease = { view -> view.player = null },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Poster(item, localUri, viewModel)
            }
            if (!unavailable && !isSplit && progress == null && (!isActiveVideo || chromeVisible)) {
                RoundButton(
                    icon = if (isActiveVideo && isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    label = stringResource(if (isActiveVideo && isPlaying) R.string.gallery_viewer_pause else R.string.gallery_viewer_play),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    when {
                        isActiveVideo -> if (player.isPlaying) player.pause() else {
                            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                            player.play()
                        }
                        videoSource != null -> onPlay(videoSource)
                        else -> wantDownload = true
                    }
                }
            }
            if (isActiveVideo && chromeVisible) {
                VideoSeekBar(player, Modifier.align(Alignment.BottomCenter))
            }
            PageStatus(progress, unavailable, isSplit, row, viewModel, onRetry = { failed = false; retryTick++ })
        }
    } else {
        ZoomableBox(resetKey = item.key, onTap = onTap) {
            Poster(item, localUri, viewModel)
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
            PageStatus(progress, unavailable, isSplit, row, viewModel, onRetry = { failed = false; retryTick++ })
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
    val modifier = Modifier
        .align(Alignment.Center)
        .padding(32.dp)
        .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.large)
        .padding(20.dp)
    when {
        progress != null -> Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(progress = { progress }, color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.gallery_viewer_downloading, (progress * 100).toInt()), color = Color.White)
        }
        isSplit && row != null -> Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                stringResource(R.string.gallery_split_message, row.partCount),
                color = Color.White,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { viewModel.restoreToPhone(row) }) { Text(stringResource(R.string.gallery_restore_to_phone)) }
        }
        unavailable -> Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp))
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.gallery_viewer_failed), color = Color.White, textAlign = TextAlign.Center)
            if (row != null) {
                Spacer(Modifier.height(12.dp))
                FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.gallery_viewer_try_again)) }
            }
        }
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

@Composable
private fun RoundButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(68.dp)
            .background(Color.Black.copy(alpha = 0.45f), CircleShape)
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(40.dp))
    }
}

@Composable
private fun VideoSeekBar(player: ExoPlayer, modifier: Modifier) {
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(player) {
        while (isActive) {
            if (!dragging) position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.takeIf { it > 0L } ?: 0L
            delay(250)
        }
    }
    val fraction = if (dragging) dragFraction else if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f))))
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(formatTime(if (dragging) (dragFraction * duration).toLong() else position), color = Color.White, style = MaterialTheme.typography.labelMedium)
        Slider(
            value = fraction,
            onValueChange = { dragging = true; dragFraction = it },
            onValueChangeFinished = {
                if (duration > 0L) player.seekTo((dragFraction * duration).toLong())
                dragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f)
            ),
            modifier = Modifier.weight(1f)
        )
        Text(formatTime(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.width(2.dp))
    }
}

private fun formatTime(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Pinch to zoom and double-tap to zoom a picture. One finger at normal size is left to the pager
 * (swipe to the next/previous item); once zoomed in, one finger moves the picture.
 */
@Composable
private fun ZoomableBox(resetKey: Any, onTap: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    var scale by remember(resetKey) { mutableFloatStateOf(1f) }
    var offset by remember(resetKey) { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun clamp(o: Offset, s: Float): Offset {
        val maxX = size.width * (s - 1f) / 2f
        val maxY = size.height * (s - 1f) / 2f
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(resetKey) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { tap ->
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            val target = 2.5f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            scale = target
                            offset = clamp((center - tap) * (target - 1f), target)
                        }
                    }
                )
            }
            .pointerInput(resetKey) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            val newScale = (scale * event.calculateZoom()).coerceIn(1f, 5f)
                            scale = newScale
                            offset = if (newScale > 1f) clamp(offset + event.calculatePan(), newScale) else Offset.Zero
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
        contentAlignment = Alignment.Center,
        content = content
    )
}

/** Black, full-screen look: the status and navigation bars hide together with the viewer's bar. */
@Composable
private fun SystemBarsForViewer(chromeVisible: Boolean) {
    val view = LocalView.current
    val activity = LocalContext.current.findActivity() ?: return
    val controller = remember(activity, view) { WindowCompat.getInsetsController(activity.window, view) }
    DisposableEffect(controller) {
        val lightStatus = controller.isAppearanceLightStatusBars
        val lightNav = controller.isAppearanceLightNavigationBars
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = lightStatus
            controller.isAppearanceLightNavigationBars = lightNav
        }
    }
    LaunchedEffect(chromeVisible) {
        if (chromeVisible) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
