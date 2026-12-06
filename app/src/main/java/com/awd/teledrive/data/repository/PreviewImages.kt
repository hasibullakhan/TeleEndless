package com.awd.teledrive.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Makes the small sharp preview pictures shown in grids and lists (photos, video frames, the first
 * page of a PDF) and knows where they are kept: `cache/sharp_previews/<unique id>.jpg`
 * (`.e.jpg` for encrypted files, whose preview exists only inside TeleNest).
 *
 * Used by [SharpPreviewManager] (made from a download) and by the upload (made from the file
 * that is being uploaded, so a new file is sharp right away without any download).
 */
object PreviewImages {
    private const val TAG = "PreviewImages"

    /** Grid cells crop to a square-ish box, so the short side is what has to stay sharp. */
    const val TARGET_SHORT_SIDE = 540
    private const val PDF_WIDTH = 600
    private const val JPEG_QUALITY = 86

    enum class Kind { IMAGE, VIDEO, PDF }

    fun kindOf(mimeType: String, fileName: String = ""): Kind? {
        val mime = mimeType.lowercase()
        return when {
            mime.startsWith("image/") && mime != "image/gif" && !mime.contains("svg") -> Kind.IMAGE
            mime.startsWith("video/") -> Kind.VIDEO
            mime == "application/pdf" || fileName.lowercase().endsWith(".pdf") -> Kind.PDF
            else -> null
        }
    }

    fun dir(context: Context): File = File(context.cacheDir, CacheFiles.SHARP_DIR).apply { mkdirs() }

    fun keyOf(remoteUniqueId: String): String = remoteUniqueId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    fun fileFor(context: Context, remoteUniqueId: String, encrypted: Boolean): File =
        File(dir(context), keyOf(remoteUniqueId) + if (encrypted) ".e.jpg" else ".jpg")

    /** Writes the preview of [source] to [target]. False when the file cannot be read as [kind]. */
    fun write(kind: Kind, source: File, target: File): Boolean = try {
        when (kind) {
            Kind.IMAGE -> writeImage(source, target)
            Kind.VIDEO -> writeVideoFrame(source, target)
            Kind.PDF -> writePdfPage(source, target)
        }
    } catch (e: OutOfMemoryError) {
        false
    } catch (e: Exception) {
        Log.w(TAG, "Preview failed: ${e.message}")
        false
    }

    private fun writeImage(source: File, target: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET_SHORT_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false
        val rotated = runCatching { com.awd.teledrive.gallery.GalleryMetadata.rotateByExif(decoded, source) }.getOrDefault(decoded)
        return saveJpeg(scaleToShortSide(rotated), target)
    }

    private fun writeVideoFrame(source: File, target: File): Boolean {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(source.absolutePath)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return false
        if (looksEmpty(frame)) {
            frame.recycle()
            return false
        }
        return saveJpeg(scaleToShortSide(frame), target)
    }

    private fun writePdfPage(source: File, target: File): Boolean {
        ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return false
                renderer.openPage(0).use { page ->
                    val w = PDF_WIDTH
                    val h = (page.height.toFloat() / page.width.coerceAtLeast(1) * w).toInt().coerceIn(1, w * 2)
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return saveJpeg(bitmap, target)
                }
            }
        }
    }

    /**
     * A frame decoded from missing data is one flat colour. Such a frame is not shown; the grid
     * keeps Telegram's own small picture instead.
     */
    private fun looksEmpty(frame: Bitmap): Boolean {
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0) return true
        val first = frame.getPixel(w / 2, h / 2)
        var same = 0
        var total = 0
        for (yi in 1..9) for (xi in 1..9) {
            val p = frame.getPixel(w * xi / 10, h * yi / 10)
            total++
            if (close(p, first)) same++
        }
        return same == total
    }

    private fun close(a: Int, b: Int): Boolean =
        Math.abs(Color.red(a) - Color.red(b)) < 6 && Math.abs(Color.green(a) - Color.green(b)) < 6 && Math.abs(Color.blue(a) - Color.blue(b)) < 6

    private fun scaleToShortSide(src: Bitmap): Bitmap {
        val shortSide = minOf(src.width, src.height).coerceAtLeast(1)
        val scale = TARGET_SHORT_SIDE.toFloat() / shortSide
        if (scale >= 1f) return src
        val out = Bitmap.createScaledBitmap(
            src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true
        )
        if (out !== src) src.recycle()
        return out
    }

    private fun saveJpeg(bitmap: Bitmap, target: File): Boolean {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out) }
        bitmap.recycle()
        if (tmp.length() == 0L) {
            tmp.delete()
            return false
        }
        if (target.exists()) target.delete()
        return tmp.renameTo(target)
    }
}
