package com.awd.teledrive.ui.screens.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Android
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.awd.teledrive.R
import com.awd.teledrive.data.repository.HomeIncomingPhase
import com.awd.teledrive.data.repository.HomeIncomingUpload
import java.io.File
import kotlin.math.roundToInt

/**
 * Grid card shown immediately in the target Home folder as soon as the user confirms upload.
 * Matches [DriveGridItem] dimensions so hand-over to the confirmed file has zero layout jump.
 */
@Composable
fun HomeIncomingGridCard(
    item: HomeIncomingUpload,
    onTapActive: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isFailed = item.phase == HomeIncomingPhase.FAILED
    val isCancelled = item.phase == HomeIncomingPhase.CANCELLED
    val isTerminal = item.isTerminalFailureOrCancel
    val animatedProgress by animateFloatAsState(
        targetValue = item.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 220),
        label = "home_incoming_grid_progress"
    )
    val pct = (animatedProgress * 100f).roundToInt().coerceIn(0, 100)
    val phaseLabel = incomingPhaseLabel(item)
    val thumbRequest = remember(item.localThumbPath) {
        item.localThumbPath?.let { path ->
            val file = File(path)
            if (file.isFile) {
                ImageRequest.Builder(context)
                    .data(file)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .crossfade(150)
                    .build()
            } else null
        }
    }

    val borderColor = when {
        isFailed -> MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
        isCancelled -> MaterialTheme.colorScheme.outlineVariant
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    }

    OutlinedCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("incoming_upload_grid_${item.id}")
            .clickable {
                if (isTerminal && item.canRetry) onRetry() else onTapActive()
            },
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (isFailed) {
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.14f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                if (thumbRequest != null) {
                    AsyncImage(
                        model = thumbRequest,
                        contentDescription = item.fileName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = incomingFileIcon(item),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                        modifier = Modifier.size(42.dp)
                    )
                }

                // Scrim for crisp progress ring / status readability on any thumbnail
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.32f),
                                    Color.Black.copy(alpha = 0.52f)
                                )
                            )
                        )
                )

                // Top-start lock badge for encrypted uploads
                if (item.encrypted) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .size(22.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                // Top-end cancel / remove action (48dp touch target)
                IconButton(
                    onClick = { if (isTerminal) onRemove() else onCancel() },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(48.dp)
                        .testTag(if (isTerminal) "incoming_remove_${item.id}" else "incoming_cancel_${item.id}")
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .background(Color.Black.copy(alpha = 0.58f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(
                                if (isTerminal) R.string.incoming_remove else R.string.incoming_cancel
                            ),
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                // Center progress ring or failure/retry badge
                if (isTerminal) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (item.canRetry) Icons.Default.Refresh else Icons.Default.ErrorOutline,
                                    contentDescription = stringResource(R.string.incoming_retry),
                                    tint = if (isFailed) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        if (item.canRetry) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .testTag("incoming_retry_${item.id}")
                                    .clickable(onClick = onRetry)
                            ) {
                                Text(
                                    text = stringResource(R.string.incoming_retry),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                } else {
                    Box(contentAlignment = Alignment.Center) {
                        if (item.phase == HomeIncomingPhase.WAITING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(48.dp),
                                strokeWidth = 3.dp,
                                color = Color.White,
                                trackColor = Color.White.copy(alpha = 0.28f)
                            )
                        } else {
                            CircularProgressIndicator(
                                progress = { animatedProgress },
                                modifier = Modifier.size(48.dp),
                                strokeWidth = 3.5.dp,
                                color = Color.White,
                                trackColor = Color.White.copy(alpha = 0.28f)
                            )
                        }
                        Text(
                            text = if (item.phase == HomeIncomingPhase.WAITING) "…" else "$pct%",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Bottom phase pill inside preview area
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isFailed) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.9f)
                    } else {
                        Color.Black.copy(alpha = 0.62f)
                    },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                ) {
                    Text(
                        text = phaseLabel,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            // Bottom title & size / error line matching DriveGridItem footer
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = item.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                val subtitle = when {
                    isFailed && !item.errorMessage.isNullOrBlank() -> item.errorMessage
                    isCancelled -> stringResource(R.string.incoming_phase_cancelled)
                    item.totalSize > 0L -> formatIncomingSize(item.totalSize)
                    else -> phaseLabel
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * List row shown immediately in the target Home folder for an incoming upload.
 */
@Composable
fun HomeIncomingListItem(
    item: HomeIncomingUpload,
    onTapActive: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isFailed = item.phase == HomeIncomingPhase.FAILED
    val isTerminal = item.isTerminalFailureOrCancel
    val animatedProgress by animateFloatAsState(
        targetValue = item.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 220),
        label = "home_incoming_list_progress"
    )
    val pct = (animatedProgress * 100f).roundToInt().coerceIn(0, 100)
    val phaseLabel = incomingPhaseLabel(item)
    val thumbRequest = remember(item.localThumbPath) {
        item.localThumbPath?.let { path ->
            val file = File(path)
            if (file.isFile) {
                ImageRequest.Builder(context)
                    .data(file)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .crossfade(150)
                    .build()
            } else null
        }
    }

    ListItem(
        modifier = modifier
            .fillMaxWidth()
            .testTag("incoming_upload_list_${item.id}")
            .clickable {
                if (isTerminal && item.canRetry) onRetry() else onTapActive()
            },
        leadingContent = {
            Surface(
                color = if (isFailed) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (thumbRequest != null) {
                        AsyncImage(
                            model = thumbRequest,
                            contentDescription = item.fileName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.42f))
                        )
                    } else {
                        Icon(
                            imageVector = incomingFileIcon(item),
                            contentDescription = null,
                            tint = if (isFailed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    if (!isTerminal) {
                        if (item.phase == HomeIncomingPhase.WAITING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.5.dp,
                                color = if (thumbRequest != null) Color.White else MaterialTheme.colorScheme.primary
                            )
                        } else {
                            CircularProgressIndicator(
                                progress = { animatedProgress },
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.5.dp,
                                color = if (thumbRequest != null) Color.White else MaterialTheme.colorScheme.primary,
                                trackColor = (if (thumbRequest != null) Color.White else MaterialTheme.colorScheme.primary).copy(alpha = 0.25f)
                            )
                        }
                    } else if (isFailed) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = if (thumbRequest != null) Color.White else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        },
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.fileName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (item.encrypted) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.outline
                    )
                }
            }
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val detailLine = buildString {
                    append(phaseLabel)
                    if (!isTerminal && item.phase != HomeIncomingPhase.WAITING) {
                        append(" · ")
                        append(pct)
                        append("%")
                    }
                    if (isFailed && !item.errorMessage.isNullOrBlank()) {
                        append(" · ")
                        append(item.errorMessage)
                    } else if (item.totalSize > 0L) {
                        append(" · ")
                        append(formatIncomingSize(item.totalSize))
                    }
                }
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!isTerminal) {
                    if (item.phase == HomeIncomingPhase.WAITING) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(50))
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(50))
                        )
                    }
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isTerminal && item.canRetry) {
                    IconButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag("incoming_retry_${item.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.incoming_retry),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                IconButton(
                    onClick = { if (isTerminal) onRemove() else onCancel() },
                    modifier = Modifier.testTag(if (isTerminal) "incoming_remove_${item.id}" else "incoming_cancel_${item.id}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(
                            if (isTerminal) R.string.incoming_remove else R.string.incoming_cancel
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    )
}

@Composable
private fun incomingPhaseLabel(item: HomeIncomingUpload): String {
    val detail = item.statusDetail?.takeIf { it.isNotBlank() }
    return when (item.phase) {
        HomeIncomingPhase.WAITING -> detail ?: stringResource(R.string.incoming_phase_waiting)
        HomeIncomingPhase.PREPARING -> detail ?: stringResource(R.string.incoming_phase_preparing)
        HomeIncomingPhase.LOCKING -> detail ?: stringResource(R.string.incoming_phase_locking)
        HomeIncomingPhase.UPLOADING -> detail ?: stringResource(R.string.incoming_phase_uploading)
        HomeIncomingPhase.COMPLETED -> stringResource(R.string.completed)
        HomeIncomingPhase.FAILED -> stringResource(R.string.incoming_phase_failed)
        HomeIncomingPhase.CANCELLED -> stringResource(R.string.incoming_phase_cancelled)
    }
}

private fun incomingFileIcon(item: HomeIncomingUpload): ImageVector {
    val mime = item.mimeType.lowercase()
    return when {
        mime.startsWith("image/") -> Icons.Default.Image
        mime.startsWith("video/") -> Icons.Default.Movie
        mime.startsWith("audio/") -> Icons.Default.AudioFile
        mime == "application/pdf" || item.fileName.endsWith(".pdf", ignoreCase = true) -> Icons.Default.PictureAsPdf
        item.isApkFile() -> Icons.Default.Android
        mime.startsWith("text/") -> Icons.Default.Description
        else -> Icons.Default.InsertDriveFile
    }
}

private fun formatIncomingSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(java.util.Locale.getDefault(), "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(java.util.Locale.getDefault(), "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(java.util.Locale.getDefault(), "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}
