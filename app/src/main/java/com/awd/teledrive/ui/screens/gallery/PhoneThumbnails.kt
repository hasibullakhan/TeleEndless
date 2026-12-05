package com.awd.teledrive.ui.screens.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Sharp grid previews of photos/videos that are on this phone, from the system's own thumbnail
 * cache (Android 10+). Much faster than decoding the originals, so scrolling stays smooth with
 * thousands of items. When the system's thumbnail is smaller than a tile (some phones keep tiny
 * ones), a photo is decoded from the original file at tile size instead. Kept in a small memory
 * cache; nothing is written to storage.
 */
object PhoneThumbnails {
    /** The short side a tile needs to stay sharp (3 columns on a large, dense screen). */
    private const val SIDE_PX = 480

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 6L).toInt().coerceIn(16 * 1024, 96 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** At most a few decodes at once, so a fast fling never floods the phone. */
    private val permits = Semaphore(4)

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 29

    fun cached(uri: Uri): Bitmap? = cache.get(uri.toString())

    /** The preview of [uri], or null when there is none (file gone, no access, old Android). */
    suspend fun load(context: Context, uri: Uri, isVideo: Boolean = false): Bitmap? {
        if (!isSupported) return null
        cached(uri)?.let { return it }
        return withContext(Dispatchers.IO) {
            permits.withPermit {
                cached(uri) ?: decode(context, uri, isVideo)?.also { cache.put(uri.toString(), it) }
            }
        }
    }

    private fun decode(context: Context, uri: Uri, isVideo: Boolean): Bitmap? {
        if (Build.VERSION.SDK_INT < 29) return null
        val thumb = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(SIDE_PX * 4 / 3, SIDE_PX * 4 / 3), null)
        }.getOrNull()
        if (isVideo) return thumb
        if (thumb != null && minOf(thumb.width, thumb.height) >= SIDE_PX * 3 / 4) return thumb
        // The system thumbnail is too small for a tile: read the photo itself at tile size.
        return decodeOriginal(context, uri) ?: thumb
    }

    @androidx.annotation.RequiresApi(29)
    private fun decodeOriginal(context: Context, uri: Uri): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val short = minOf(w, h)
            if (short > SIDE_PX) {
                val scale = SIDE_PX.toFloat() / short
                decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull()
}
