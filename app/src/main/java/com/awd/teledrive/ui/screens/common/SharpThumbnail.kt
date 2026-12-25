package com.awd.teledrive.ui.screens.common

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.awd.teledrive.data.repository.SharpPreviewManager
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SharpPreviewEntryPoint {
    fun sharpPreviewManager(): SharpPreviewManager
}

/**
 * Picture request for a grid or list cell. Starts with Telegram's small thumbnail and switches to
 * a sharp copy as soon as it is ready (see SharpPreviewManager).
 *
 * For encrypted `[ENC]` files, the sharp preview is decoded from RAM/AES-GCM bytes and Coil disk
 * caching is explicitly disabled so plaintext JPEG bytes never touch disk (E-01).
 */
@Composable
fun rememberThumbnailRequest(
    file: DriveItem.File?,
    cachePrefix: String,
    decodeSizePx: Int = 256
): ImageRequest? {
    if (file == null) return null
    val context = LocalContext.current
    val manager = remember { sharpPreviewManager(context) }

    val isImage = file.mimeType.startsWith("image/")
    val fullLocalImage = if (isImage && !file.isEncrypted) file.localPath?.takeIf { it.isNotEmpty() } else null
    val baseModel = if (file.isEncrypted) null
        else file.thumbnailPath?.takeIf { it.isNotEmpty() } ?: file.localPath?.takeIf { it.isNotEmpty() }

    val sharp by produceState<Any?>(
        initialValue = remember(file.remoteUniqueId, file.isEncrypted) { manager.cachedPreviewModel(file) },
        file.remoteUniqueId,
        file.localPath,
        file.isEncrypted
    ) {
        if (value == null && manager.isEligible(file)) {
            var tries = 0
            while (value == null && tries++ < 30) {
                value = manager.loadPreviewModel(file)
                if (value == null) kotlinx.coroutines.delay(if (tries < 4) 3_000L else 10_000L)
            }
        }
    }

    val model: Any = sharp ?: fullLocalImage ?: baseModel ?: return null
    val placeholderKey = baseModel?.takeIf { it != model }?.let { "${cachePrefix}_${decodeSizePx}_$it" }
    return remember(model, placeholderKey, file.isEncrypted, file.remoteUniqueId, decodeSizePx) {
        if (file.isEncrypted) {
            val memKey = "enc_${cachePrefix}_${decodeSizePx}_${file.remoteUniqueId}"
            ImageRequest.Builder(context)
                .data(model)
                .size(decodeSizePx, decodeSizePx)
                .memoryCacheKey(memKey)
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(120)
                .build()
        } else {
            val key = "${cachePrefix}_${decodeSizePx}_$model"
            ImageRequest.Builder(context)
                .data(model)
                .size(decodeSizePx, decodeSizePx)
                .memoryCacheKey(key)
                .diskCacheKey(key)
                .apply { if (placeholderKey != null) placeholderMemoryCacheKey(placeholderKey) }
                .crossfade(120)
                .build()
        }
    }
}

private fun sharpPreviewManager(context: Context): SharpPreviewManager =
    EntryPointAccessors.fromApplication(context.applicationContext, SharpPreviewEntryPoint::class.java)
        .sharpPreviewManager()

/**
 * Starts making sharp previews for the first files of the open folder in the background, so they
 * are ready before the user scrolls to them. Keying is bounded to the first 36 files so opening a
 * 2,600+ file folder does zero large-list allocations on the main thread.
 */
@Composable
fun PrefetchSharpPreviews(files: List<DriveItem.File>) {
    val context = LocalContext.current
    val manager = remember { sharpPreviewManager(context) }
    val headIds = remember(files) {
        val count = minOf(files.size, 36)
        List(count) { idx -> files[idx].remoteUniqueId }
    }
    androidx.compose.runtime.LaunchedEffect(headIds) {
        manager.prefetch(files)
    }
}
