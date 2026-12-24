package com.awd.teledrive.ui.screens.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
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
import com.awd.teledrive.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * The full-screen media viewer used by the Gallery, Drive folders and the Vault: black screen,
 * swipe left/right between items, pinch/double-tap zoom, videos play inline, one tap hides the
 * top bar together with the phone's status and navigation bars.
 */

/** One video player shared by every page of a viewer: it follows the video that is on screen. */
@Stable
class ViewerPlayback internal constructor(val player: ExoPlayer) {
    var activeKey by mutableStateOf<String?>(null)
        internal set
    var errorKey by mutableStateOf<String?>(null)
        internal set
    var isPlaying by mutableStateOf(false)
        internal set

    fun play(key: String, source: String) {
        errorKey = null
        player.setMediaItem(MediaItem.fromUri(source))
        player.prepare()
        player.playWhenReady = true
        activeKey = key
    }

    fun toggle() {
        if (player.isPlaying) player.pause() else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
            player.play()
        }
    }

    fun stop() {
        player.stop()
        player.clearMediaItems()
        activeKey = null
    }

    fun clearError(key: String) {
        if (errorKey == key) errorKey = null
    }
}

/** One player that plays normal addresses and `tdsplit://` streams of big files stored in several parts. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun buildViewerPlayer(context: android.content.Context): ExoPlayer {
    val factory = com.awd.teledrive.data.stream.RoutingDataSourceFactory(
        androidx.media3.datasource.DefaultDataSource.Factory(context)
    )
    return ExoPlayer.Builder(context)
        .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory))
        .build()
}

@Composable
fun rememberViewerPlayback(): ViewerPlayback {
    val context = LocalContext.current
    val playback = remember { ViewerPlayback(buildViewerPlayer(context)) }
    DisposableEffect(playback) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                playback.isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                playback.errorKey = playback.activeKey
                playback.activeKey = null
            }
        }
        playback.player.addListener(listener)
        onDispose {
            playback.player.removeListener(listener)
            playback.player.release()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { playback.player.pause() }
    return playback
}

/** What a page needs to know about the viewer around it. */
@Stable
class ViewerPageState(
    val key: String,
    val isCurrent: Boolean,
    val chromeVisible: Boolean,
    val playback: ViewerPlayback,
    val onTap: () -> Unit
) {
    val isActiveVideo: Boolean get() = playback.activeKey == key
    val isPlaying: Boolean get() = playback.isPlaying && playback.activeKey == key
    val playError: Boolean get() = playback.errorKey == key
}

/**
 * Pager, top bar, player and system bars of the viewer. [pageContent] draws one item; use
 * [ViewerImagePage] / [ViewerVideoPage] for pictures and videos.
 *
 * @param window the window to make full screen; null for the activity (pass the dialog's window
 *   when the viewer is shown in a Dialog).
 */
@Composable
fun MediaViewerScaffold(
    count: Int,
    initialPage: Int,
    keyOf: (Int) -> String,
    titleOf: (Int) -> String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    pagerState: PagerState = rememberPagerState(initialPage = initialPage.coerceIn(0, (count - 1).coerceAtLeast(0))) { count },
    actions: @Composable RowScope.(page: Int) -> Unit = {},
    pageContent: @Composable (page: Int, state: ViewerPageState) -> Unit
) {
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    val playback = rememberViewerPlayback()
    SystemBarsForViewer(chromeVisible)

    // Clamp page when items shrink (e.g. deleting the last item while viewing it, A-01/A-08).
    LaunchedEffect(count) {
        if (count > 0 && pagerState.currentPage >= count) {
            pagerState.scrollToPage(count - 1)
        }
    }

    // Swiped to another page: stop the video of the page that left.
    LaunchedEffect(pagerState.settledPage, count) {
        val active = playback.activeKey
        if (active != null && (count == 0 || active != keyOf(pagerState.settledPage.coerceIn(0, count - 1)))) playback.stop()
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (count == 0) {
            CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center))
        } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 1,
                pageSpacing = 12.dp,
                key = { if (it in 0 until count) keyOf(it) else "removed_$it" }
            ) { page ->
                if (page !in 0 until count) return@HorizontalPager
                val key = keyOf(page)
                val state = ViewerPageState(
                    key = key,
                    isCurrent = pagerState.settledPage == page,
                    chromeVisible = chromeVisible,
                    playback = playback,
                    onTap = { chromeVisible = !chromeVisible }
                )
                pageContent(page, state)
            }
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            val page = pagerState.currentPage.coerceIn(0, (count - 1).coerceAtLeast(0))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        if (count > 0) titleOf(page) else "",
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (count > 0) {
                        Text(
                            "${page + 1} / $count",
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                if (count > 0) actions(page)
            }
        }
    }
}

/** A white icon button for the viewer's top bar. */
@Composable
fun ViewerAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, contentDescription = label, tint = Color.White) }
}

/**
 * A zoomable picture page. [poster] is drawn at once (a small preview) and [content] on top of it
 * (the full picture, when there is one). [overlay] shows progress or errors.
 */
@Composable
fun ViewerImagePage(
    state: ViewerPageState,
    poster: @Composable BoxScope.() -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable BoxScope.() -> Unit
) {
    Box(Modifier.fillMaxSize()) {
        ZoomableBox(resetKey = state.key, onTap = state.onTap) {
            poster()
            content()
        }
        overlay()
    }
}

/**
 * A video page. Plays inline once [source] (a file path or content URI) is known: by itself when
 * [autoPlay], else after a tap on play. Without a source, play calls [onNeedSource] (start a
 * download or decryption). [onPlayError] is called when the player could not play the source.
 */
@Composable
fun ViewerVideoPage(
    state: ViewerPageState,
    source: String?,
    canPlay: Boolean,
    autoPlay: Boolean = true,
    onNeedSource: () -> Unit = {},
    onPlayError: () -> Unit = {},
    poster: @Composable BoxScope.() -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {}
) {
    val playback = state.playback
    LaunchedEffect(state.key, state.isCurrent, source) {
        if (autoPlay && state.isCurrent && source != null && !state.isActiveVideo) playback.play(state.key, source)
    }
    val errorCallback by rememberUpdatedState(onPlayError)
    LaunchedEffect(state.playError) {
        if (state.playError) {
            playback.clearError(state.key)
            errorCallback()
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(state.key) { detectTapGestures(onTap = { state.onTap() }) }
    ) {
        if (state.isActiveVideo) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                update = { view -> view.player = playback.player },
                onRelease = { view -> view.player = null },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { poster() }
        }
        if (canPlay && (!state.isActiveVideo || state.chromeVisible)) {
            RoundButton(
                icon = if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                label = stringResource(if (state.isPlaying) R.string.gallery_viewer_pause else R.string.gallery_viewer_play),
                modifier = Modifier.align(Alignment.Center)
            ) {
                when {
                    state.isActiveVideo -> playback.toggle()
                    source != null -> playback.play(state.key, source)
                    else -> onNeedSource()
                }
            }
        }
        if (state.isActiveVideo && state.chromeVisible) {
            VideoSeekBar(playback.player, Modifier.align(Alignment.BottomCenter))
        }
        overlay()
    }
}

/** Progress ("Downloading 40 %", "Decrypting…") in the middle of a page. */
@Composable
fun BoxScope.ViewerProgress(progress: Float?, label: String) {
    Column(
        Modifier
            .align(Alignment.Center)
            .padding(32.dp)
            .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.large)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (progress != null && progress > 0f) {
            CircularProgressIndicator(progress = { progress }, color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
        } else {
            CircularProgressIndicator(color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
        }
        Spacer(Modifier.height(10.dp))
        Text(label, color = Color.White, textAlign = TextAlign.Center)
    }
}

/** "Could not open" with an optional retry button, in the middle of a page. */
@Composable
fun BoxScope.ViewerError(message: String, onRetry: (() -> Unit)?) {
    Column(
        Modifier
            .align(Alignment.Center)
            .padding(32.dp)
            .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.large)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp))
        Spacer(Modifier.height(8.dp))
        Text(message, color = Color.White, textAlign = TextAlign.Center)
        if (onRetry != null) {
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.gallery_viewer_try_again)) }
        }
    }
}

@Composable
fun RoundButton(
    icon: ImageVector,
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
fun VideoSeekBar(player: ExoPlayer, modifier: Modifier) {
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
        Text(formatViewerTime(if (dragging) (dragFraction * duration).toLong() else position), color = Color.White, style = MaterialTheme.typography.labelMedium)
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
        Text(formatViewerTime(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.width(2.dp))
    }
}

fun formatViewerTime(ms: Long): String {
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
fun ZoomableBox(resetKey: Any, onTap: () -> Unit, content: @Composable BoxScope.() -> Unit) {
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

/**
 * Black, full-screen look: the status and navigation bars hide together with the viewer's bar.
 * Works on the activity's window, or on a Dialog's own window when shown in a Dialog.
 */
@Composable
fun SystemBarsForViewer(chromeVisible: Boolean) {
    val view = LocalView.current
    val context = LocalContext.current
    val window: Window = remember(view, context) {
        (view as? DialogWindowProvider)?.window
            ?: (view.parent as? DialogWindowProvider)?.window
            ?: context.findActivity()?.window
    } ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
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

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
