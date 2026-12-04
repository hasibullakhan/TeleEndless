package com.awd.teledrive.ui.screens.gallery

import android.content.Context
import android.graphics.Bitmap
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
 * thousands of items. Kept in a small memory cache; nothing is written to storage.
 */
object PhoneThumbnails {
    /** Large enough for a sharp tile in a 3-column grid on a big screen. */
    private const val SIDE_PX = 420

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 6L).toInt().coerceIn(16 * 1024, 96 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** At most a few decodes at once, so a fast fling never floods the phone. */
    private val permits = Semaphore(4)

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 29

    fun cached(uri: Uri): Bitmap? = cache.get(uri.toString())

    /** The system thumbnail of [uri], or null when there is none (file gone, no access, old Android). */
    suspend fun load(context: Context, uri: Uri): Bitmap? {
        if (!isSupported) return null
        cached(uri)?.let { return it }
        return withContext(Dispatchers.IO) {
            permits.withPermit {
                cached(uri) ?: runCatching {
                    if (Build.VERSION.SDK_INT >= 29) context.contentResolver.loadThumbnail(uri, Size(SIDE_PX, SIDE_PX), null) else null
                }.getOrNull()?.also { cache.put(uri.toString(), it) }
            }
        }
    }
}
