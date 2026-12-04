package com.awd.teledrive.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the capture date of a photo/video and makes the small preview picture sent next to it.
 * Only date tags are read: location and other metadata are never read, logged or changed (they
 * stay inside the original file, which is uploaded byte for byte).
 */
@Singleton
class GalleryMetadata @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mediaStore: GalleryMediaStore
) {

    /**
     * Capture time in the documented order: the file's own EXIF/video tag, then the phone's media
     * capture date. Never the upload, worker or file-system creation time.
     * [localCopy] is the complete original already copied into the app (null for split files).
     */
    fun readCapture(item: PhoneMedia, localCopy: File?): CaptureTime {
        val exif = if (!item.isVideo) readExifCapture(item, localCopy) else null
        val video = if (item.isVideo) readVideoCapture(item, localCopy) else null
        val device = CaptureTimeParser.fromDeviceTaken(item.dateTakenMs, item.dateModifiedSec, Build.VERSION.SDK_INT)
        return CaptureTimeParser.resolve(exif, video, device)
    }

    /**
     * Camera that took a photo, from its EXIF make and model ("Samsung SM-S918B"). Null for videos
     * and for files without these tags. Nothing else is read.
     */
    fun readCamera(item: PhoneMedia, localCopy: File?): String? {
        if (item.isVideo) return null
        return runCatching {
            val exif = if (localCopy != null) {
                ExifInterface(localCopy.absolutePath)
            } else {
                mediaStore.openOriginal(item)?.use { ExifInterface(it) } ?: return null
            }
            cameraName(exif.getAttribute(ExifInterface.TAG_MAKE), exif.getAttribute(ExifInterface.TAG_MODEL))
        }.getOrNull()
    }

    private fun readExifCapture(item: PhoneMedia, localCopy: File?): CaptureTime? = runCatching {
        val exif = if (localCopy != null) {
            ExifInterface(localCopy.absolutePath)
        } else {
            mediaStore.openOriginal(item)?.use { ExifInterface(it) } ?: return null
        }
        CaptureTimeParser.fromExif(
            exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
            exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL),
            exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
        ) ?: CaptureTimeParser.fromExif(
            // "Digitized" is the moment a digital camera recorded the picture.
            exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
            exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED),
            exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED)
        )
    }.getOrNull()

    private fun readVideoCapture(item: PhoneMedia, localCopy: File?): CaptureTime? {
        val retriever = MediaMetadataRetriever()
        return try {
            if (localCopy != null) {
                retriever.setDataSource(localCopy.absolutePath)
            } else {
                val uri = mediaStore.originalUri(item) ?: return null
                retriever.setDataSource(context, uri)
            }
            CaptureTimeParser.fromVideoDate(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Writes a JPEG preview (max 320 px, under 200 KB, the size Telegram accepts for document
     * thumbnails) to [out]. Returns its width and height, or null when none could be made.
     */
    fun makeThumbnail(item: PhoneMedia, localCopy: File?, out: File): Pair<Int, Int>? {
        val bitmap = loadPreviewBitmap(item, localCopy) ?: return null
        return try {
            val scaled = scaleDown(bitmap, MAX_THUMB_SIDE)
            var quality = 82
            while (true) {
                FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                if (out.length() <= MAX_THUMB_BYTES || quality <= 40) break
                quality -= 12
            }
            val size = scaled.width to scaled.height
            if (scaled !== bitmap) scaled.recycle()
            if (out.length() in 1..MAX_THUMB_BYTES) size else null
        } catch (_: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun loadPreviewBitmap(item: PhoneMedia, localCopy: File?): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            // The system thumbnail is already upright (EXIF rotation applied) and cached.
            val uri = mediaStore.contentUri(item.volumeName, item.mediaId, item.isVideo)
            runCatching { context.contentResolver.loadThumbnail(uri, Size(512, 512), null) }.getOrNull()?.let { return it }
        }
        if (localCopy == null) return null
        return if (item.isVideo) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(localCopy.absolutePath)
                r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.frameAtTime
            } catch (_: Exception) {
                null
            } finally {
                runCatching { r.release() }
            }
        } else {
            decodeUprightImage(localCopy, 512)
        }
    }

    private fun scaleDown(src: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxSide) return src
        val ratio = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * ratio).toInt().coerceAtLeast(1), (src.height * ratio).toInt().coerceAtLeast(1), true)
    }

    companion object {
        /** This phone, as shown in an item's details ("Backed up from"). */
        fun thisDevice(): String = cameraName(Build.MANUFACTURER, Build.MODEL) ?: "Android"

        /** "Make Model" without repeating the make when the model already starts with it. */
        fun cameraName(make: String?, model: String?): String? {
            val mk = make?.trim()?.takeIf { it.isNotEmpty() }
            val md = model?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                mk == null && md == null -> null
                mk == null -> md
                md == null -> mk.replaceFirstChar { it.uppercase() }
                md.startsWith(mk, ignoreCase = true) -> md
                else -> mk.replaceFirstChar { it.uppercase() } + " " + md
            }
        }

        private const val MAX_THUMB_SIDE = 320
        private const val MAX_THUMB_BYTES = 200L * 1024

        /** Decodes an image at about [targetSide] px with its EXIF orientation applied. */
        fun decodeUprightImage(file: File, targetSide: Int): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetSide) sample *= 2
                val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                decoded?.let { rotateByExif(it, file) }
            }
        } catch (_: Throwable) {
            null
        }

        fun rotateByExif(bitmap: Bitmap, file: File): Bitmap {
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val m = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
                else -> return bitmap
            }
            return try {
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
                if (rotated !== bitmap) bitmap.recycle()
                rotated
            } catch (_: OutOfMemoryError) {
                bitmap
            }
        }
    }
}
