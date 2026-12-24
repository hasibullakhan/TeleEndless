package com.awd.teledrive.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated AES-256-GCM codec for on-disk encrypted preview thumbnails (`*.eprev`).
 * Ensures `[ENC]` previews NEVER write plaintext JPEG magic bytes (`FF D8 FF`) to disk (E-01).
 */
object EncryptedPreviewCodec {
    private val MAGIC = byteArrayOf('T'.code.toByte(), 'N'.code.toByte(), 'P'.code.toByte(), 'R'.code.toByte(), 'E'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun generateKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    fun encrypt(plainBytes: ByteArray, keyBytes: ByteArray): ByteArray {
        require(keyBytes.size == 32) { "Preview key must be 32 bytes" }
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(MAGIC)
        val ciphertext = cipher.doFinal(plainBytes)
        val out = ByteArray(MAGIC.size + iv.size + ciphertext.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        System.arraycopy(iv, 0, out, MAGIC.size, iv.size)
        System.arraycopy(ciphertext, 0, out, MAGIC.size + iv.size, ciphertext.size)
        return out
    }

    fun decrypt(blob: ByteArray, keyBytes: ByteArray): ByteArray? {
        if (keyBytes.size != 32 || blob.size <= MAGIC.size + IV_BYTES + 16) return null
        for (i in MAGIC.indices) {
            if (blob[i] != MAGIC[i]) return null
        }
        return try {
            val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
            val ciphertext = blob.copyOfRange(MAGIC.size + IV_BYTES, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    fun writeEncrypted(plainJpeg: ByteArray, keyBytes: ByteArray, target: File): Boolean {
        return try {
            val blob = encrypt(plainJpeg, keyBytes)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { it.write(blob) }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                false
            } else true
        } catch (_: Exception) {
            false
        }
    }

    fun readDecrypted(target: File, keyBytes: ByteArray): ByteArray? {
        if (!target.isFile || target.length() <= MAGIC.size + IV_BYTES + 16) return null
        return try {
            decrypt(target.readBytes(), keyBytes)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Makes the small sharp preview pictures shown in grids and lists (photos, video frames, the first
 * page of a PDF) and knows where they are kept:
 * - normal files: `cache/sharp_previews/<unique id>.jpg`
 * - encrypted `[ENC]` files: `cache/sharp_previews/<unique id>.eprev` (AES-256-GCM encrypted, never plaintext JPEG).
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
        File(dir(context), keyOf(remoteUniqueId) + if (encrypted) ".eprev" else ".jpg")

    /**
     * Purges all encrypted preview caches (`*.eprev`), legacy plaintext encrypted previews (`*.e.jpg`),
     * temporary decrypted preview staging dirs (`enc_preview_tmp`), and decrypted viewer files (`prev_dec_*`).
     */
    fun purgeEncryptedArtifacts(context: Context) {
        runCatching {
            val sharpDir = File(context.cacheDir, CacheFiles.SHARP_DIR)
            if (sharpDir.isDirectory) {
                sharpDir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".eprev") || f.name.endsWith(".eprev.tmp") ||
                        f.name.endsWith(".e.jpg") || f.name.endsWith(".e.jpg.tmp")
                    ) {
                        f.delete()
                    }
                }
            }
            File(context.cacheDir, "enc_preview_tmp").deleteRecursively()
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("prev_dec_")) {
                    f.delete()
                }
            }
        }
    }

    /** Removes any cached preview (encrypted or normal) for the given [remoteUniqueId]s (e.g. on permanent delete). */
    fun deletePreviewsFor(context: Context, remoteUniqueIds: Collection<String>) {
        if (remoteUniqueIds.isEmpty()) return
        runCatching {
            val sharpDir = File(context.cacheDir, CacheFiles.SHARP_DIR)
            if (!sharpDir.isDirectory) return
            for (uid in remoteUniqueIds) {
                if (uid.isBlank()) continue
                val key = keyOf(uid)
                File(sharpDir, "$key.jpg").delete()
                File(sharpDir, "$key.eprev").delete()
                File(sharpDir, "$key.e.jpg").delete()
            }
        }
    }

    /** Renders a sharp preview into in-memory JPEG bytes without writing plaintext to disk. */
    fun encodeJpegBytes(kind: Kind, source: File): ByteArray? = try {
        val bitmap = when (kind) {
            Kind.IMAGE -> decodeImageBitmap(source)
            Kind.VIDEO -> decodeVideoBitmap(source)
            Kind.PDF -> decodePdfBitmap(source)
        } ?: return null
        try {
            val baos = ByteArrayOutputStream(32 * 1024)
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            val bytes = baos.toByteArray()
            if (bytes.isEmpty()) null else bytes
        } finally {
            bitmap.recycle()
        }
    } catch (_: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        Log.w(TAG, "Preview encode failed: ${e.message}")
        null
    }

    /** Writes the preview of [source] to [target] (for non-encrypted files). False when unreadable. */
    fun write(kind: Kind, source: File, target: File): Boolean = try {
        val bytes = encodeJpegBytes(kind, source) ?: return false
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { it.write(bytes) }
        if (tmp.length() == 0L) {
            tmp.delete()
            false
        } else {
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    } catch (_: OutOfMemoryError) {
        false
    } catch (e: Exception) {
        Log.w(TAG, "Preview failed: ${e.message}")
        false
    }

    private fun decodeImageBitmap(source: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET_SHORT_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val rotated = runCatching { com.awd.teledrive.gallery.GalleryMetadata.rotateByExif(decoded, source) }.getOrDefault(decoded)
        return scaleToShortSide(rotated)
    }

    private fun decodeVideoBitmap(source: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(source.absolutePath)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return null
        if (looksEmpty(frame)) {
            frame.recycle()
            return null
        }
        return scaleToShortSide(frame)
    }

    private fun decodePdfBitmap(source: File): Bitmap? {
        ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val w = PDF_WIDTH
                    val h = (page.height.toFloat() / page.width.coerceAtLeast(1) * w).toInt().coerceIn(1, w * 2)
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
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
}
