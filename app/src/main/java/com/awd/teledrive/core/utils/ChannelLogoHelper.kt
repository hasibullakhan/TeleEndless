package com.awd.teledrive.core.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.awd.teledrive.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Shared helper that prepares the default 512x512 TeleEndless logo on a solid white JPEG and
 * applies it best-effort (with 1 bounded retry on transient failure) to newly created Telegram
 * channels (Drive channel folders, picker channel folders, and Gallery backup channels).
 *
 * Existing channels and Secure Folder chats are never touched, and failures never block creation
 * or backup.
 */
object ChannelLogoHelper {
    const val LOGO_SIZE_PX = 512
    const val LOGO_JPEG_QUALITY = 92
    const val CACHE_FILE_NAME = "channel_default_logo_v1.jpg"
    const val DEFAULT_MAX_ATTEMPTS = 2
    const val DEFAULT_RETRY_DELAY_MS = 1_500L

    /**
     * Best-effort guard: ONLY applies the default channel photo when [isNewlyCreated] is true and
     * [hasExistingPhoto] is false. Retries once after [retryDelayMs] on transient failure.
     * Swallows all non-cancellation failures after logging via [onWarn].
     */
    suspend fun applyDefaultLogoForNewChannel(
        isNewlyCreated: Boolean,
        chatId: Long,
        hasExistingPhoto: Boolean = false,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
        prepareFile: suspend () -> File?,
        setPhoto: suspend (Long, File) -> Boolean,
        onWarn: (String) -> Unit
    ): Boolean {
        if (!isNewlyCreated || hasExistingPhoto || chatId == 0L) return false
        val attempts = maxAttempts.coerceAtLeast(1)
        val file = try {
            prepareFile()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            onWarn("Preparing default channel logo failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        if (file == null || !file.exists() || file.length() <= 0L) {
            onWarn("Could not prepare default channel logo file")
            return false
        }

        for (attempt in 1..attempts) {
            val ok = try {
                setPhoto(chatId, file)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onWarn("Setting default channel logo failed (attempt $attempt/$attempts): ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            if (ok) return true
            if (attempt < attempts && retryDelayMs > 0L) {
                delay(retryDelayMs)
            }
        }
        return false
    }

    /** Renders [R.drawable.ic_telenest_logo] onto a 512x512 white JPEG inside [Context.getCacheDir]. */
    suspend fun prepareDefaultLogoJpeg(context: Context): File? = withContext(Dispatchers.IO) {
        val target = File(context.cacheDir, CACHE_FILE_NAME)
        if (target.exists() && target.length() > 0L) return@withContext target
        val decoded = BitmapFactory.decodeResource(context.resources, R.drawable.ic_telenest_logo)
            ?: return@withContext null
        try {
            if (renderBitmapToWhiteJpeg(decoded, target)) target else null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    /** Draws [source] centered onto a solid white [sizePx]x[sizePx] bitmap and writes JPEG atomically. */
    fun renderBitmapToWhiteJpeg(
        source: Bitmap,
        outFile: File,
        sizePx: Int = LOGO_SIZE_PX,
        quality: Int = LOGO_JPEG_QUALITY
    ): Boolean {
        if (sizePx <= 0) return false
        outFile.parentFile?.mkdirs()
        val canvasBitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
        return try {
            val canvas = Canvas(canvasBitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, null, Rect(0, 0, sizePx, sizePx), paint)
            val compressed = FileOutputStream(tmpFile).use { fos ->
                canvasBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), fos)
            }
            if (!compressed || !tmpFile.exists() || tmpFile.length() <= 0L) {
                tmpFile.delete()
                return false
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            outFile.exists() && outFile.length() > 0L
        } catch (_: Throwable) {
            tmpFile.delete()
            false
        } finally {
            if (!canvasBitmap.isRecycled) canvasBitmap.recycle()
        }
    }
}
