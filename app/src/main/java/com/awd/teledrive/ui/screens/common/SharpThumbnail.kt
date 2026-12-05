package com.awd.teledrive.ui.screens.common

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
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
 * a sharp copy as soon as it is ready (see SharpPreviewManager). Encrypted photos/videos only get
 * the preview TeleNest made itself after decrypting them (Telegram has none of them).
 *
 * Coil sizes the decode to the cell itself, so a large cell is never filled with a tiny bitmap.
 */
@Composable
fun rememberThumbnailRequest(file: DriveItem.File?, cachePrefix: String): ImageRequest? {
    if (file == null) return null
    val context = LocalContext.current
    val manager = remember { sharpPreviewManager(context) }

    val isImage = file.mimeType.startsWith("image/")
    // An encrypted file's local copy is scrambled bytes: only the decrypted preview may be shown.
    val fullLocalImage = if (isImage && !file.isEncrypted) file.localPath?.takeIf { it.isNotEmpty() } else null
    val baseModel = if (file.isEncrypted) null
        else file.thumbnailPath?.takeIf { it.isNotEmpty() } ?: file.localPath?.takeIf { it.isNotEmpty() }

    val sharp by produceState(
        initialValue = remember(file.remoteUniqueId) { manager.cachedPreview(file) },
        file.remoteUniqueId,
        file.localPath
    ) {
        if (value == null && manager.isEligible(file)) {
            value = manager.loadPreview(file)
        }
    }

    val model = sharp ?: fullLocalImage ?: baseModel ?: return null
    val placeholderKey = baseModel?.takeIf { it != model }?.let { "${cachePrefix}_$it" }
    return remember(model, placeholderKey) {
        val key = "${cachePrefix}_$model"
        ImageRequest.Builder(context)
            .data(model)
            .memoryCacheKey(key)
            .diskCacheKey(key)
            .apply { if (placeholderKey != null) placeholderMemoryCacheKey(placeholderKey) }
            .crossfade(120)
            .build()
    }
}

private fun sharpPreviewManager(context: Context): SharpPreviewManager =
    EntryPointAccessors.fromApplication(context.applicationContext, SharpPreviewEntryPoint::class.java)
        .sharpPreviewManager()
