package com.awd.teledrive.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Sharp grid previews for pictures.
 *
 * Telegram keeps only a tiny thumbnail (at most 320 px, often 90 px) for pictures sent as files, so
 * grids looked blurry. For a picture that is on screen, this downloads the original over the
 * internet, makes one small sharp copy (about 50-100 KB) in the app's cache folder and deletes the
 * original again. Only the small copies stay, capped at [MAX_CACHE_BYTES]; Android may also clear
 * them when space runs low. Files the user downloaded or keeps offline are never touched.
 */
@Singleton
class SharpPreviewManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telegramClient: TelegramClient,
    private val driveRepository: DriveRepository,
    private val encryptionManager: com.awd.teledrive.data.secure.EncryptionManager,
    private val driveKeyRing: com.awd.teledrive.data.secure.DriveKeyRing,
    private val secureSessionManager: com.awd.teledrive.data.secure.SecureSessionManager,
    private val masterPasswordService: com.awd.teledrive.data.secure.MasterPasswordService
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dir: File by lazy { File(context.cacheDir, "sharp_previews").apply { mkdirs() } }
    private val permits = Semaphore(MAX_PARALLEL)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var createdSinceTrim = 0

    init {
        scope.launch {
            // Decrypted leftovers of an interrupted preview: never keep them.
            File(context.cacheDir, "enc_preview_tmp").deleteRecursively()
            trimCache()
        }
    }

    /**
     * True for pictures that get a sharp preview (not split, not too large). Encrypted photos and
     * videos get one too: the file is downloaded and decrypted once inside the app, and only the
     * small preview is kept in the app's private cache. Telegram itself never gets a preview of an
     * encrypted file, so nothing of it is visible outside TeleNest.
     */
    fun isEligible(file: DriveItem.File): Boolean {
        if (file.splitGroupId != null || file.totalParts > 1 || file.telegramFileId == 0) return false
        if (file.remoteUniqueId.isBlank()) return false
        val mime = file.mimeType.lowercase()
        if (file.isEncrypted) {
            return when {
                mime.startsWith("video/") -> file.size in 1..MAX_ENCRYPTED_VIDEO_BYTES
                mime.startsWith("image/") && !mime.contains("svg") -> file.size in 1..MAX_ENCRYPTED_IMAGE_BYTES
                else -> false
            }
        }
        if (!mime.startsWith("image/") || mime == "image/gif" || mime.contains("svg")) return false
        return file.size in 1..MAX_SOURCE_BYTES
    }

    /** The sharp copy if it already exists, without any network work. */
    fun cachedPreview(file: DriveItem.File): String? {
        if (!isEligible(file)) return null
        val f = previewFile(file)
        return if (f.exists() && f.length() > 0) f.absolutePath else null
    }

    /**
     * Returns the path of a sharp copy, creating it when needed. Cancelling the caller (the picture
     * scrolled off screen) also cancels the download, so only visible pictures use data.
     */
    suspend fun loadPreview(file: DriveItem.File): String? = withContext(Dispatchers.IO) {
        if (!isEligible(file)) return@withContext null
        val key = keyOf(file)
        cachedPreview(file)?.let { return@withContext it }
        if (key in failed) return@withContext null

        // Another cell is already making this preview: wait for it instead of downloading twice.
        while (!inFlight.add(key)) {
            delay(250)
            cachedPreview(file)?.let { return@withContext it }
            if (key in failed) return@withContext null
        }
        try {
            permits.withPermit { cachedPreview(file) ?: create(file) }
        } finally {
            inFlight.remove(key)
        }
    }

    private suspend fun create(file: DriveItem.File): String? {
        val target = previewFile(file)
        val existingLocal = file.localPath?.takeIf { it.isNotEmpty() && File(it).exists() }
        var downloadedHere = false
        // TDLib file ids are only valid for one app run: a stored id can point at another file
        // after a restart. Resolve the file again from its message and check its unique id.
        val known = if (existingLocal != null) null else (resolveCurrentFile(file) ?: run {
            failed.add(keyOf(file))
            return null
        })
        var tdFileId = known?.id ?: file.telegramFileId
        val sourcePath = existingLocal ?: run {
            // Already in Telegram's own cache (opened earlier)? Use it and leave it alone.
            val knownPath = known?.local?.path?.takeIf { known.local.isDownloadingCompleted && it.isNotEmpty() && File(it).exists() }
            if (knownPath != null) return@run knownPath
            val downloaded = downloadOriginal(tdFileId) ?: return null
            tdFileId = downloaded.id
            downloadedHere = true
            downloaded.local.path.takeIf { downloaded.local.isDownloadingCompleted && it.isNotEmpty() }
        }
        if (sourcePath == null) {
            failed.add(keyOf(file))
            return null
        }

        val ok = try {
            if (file.isEncrypted) writeEncryptedPreview(file, sourcePath, target) else writeSmallCopy(sourcePath, target)
        } catch (e: OutOfMemoryError) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "Preview failed for ${file.name}: ${e.message}")
            false
        }

        // The original was fetched only for this preview: remove it again so it takes no space,
        // unless the user opened, downloaded or kept this file meanwhile.
        if (downloadedHere && !driveRepository.isUserRequestedFile(tdFileId)) {
            telegramClient.send(TdApi.DeleteFile(tdFileId)) {}
            driveRepository.forgetTemporaryDownload(file.remoteUniqueId)
        }

        if (!ok) {
            failed.add(keyOf(file))
            return null
        }
        if (++createdSinceTrim >= 40) {
            createdSinceTrim = 0
            scope.launch { trimCache() }
        }
        return target.absolutePath
    }

    /**
     * The file of [file]'s message as TDLib knows it in this run, or null when the message is gone
     * or holds another file. Falls back to the stored id only when its unique id still matches.
     */
    private suspend fun resolveCurrentFile(file: DriveItem.File): TdApi.File? {
        val fromMessage = getMessage(file.parentChatId, file.id)?.let { documentOf(it, file.remoteUniqueId) }
        if (fromMessage != null) {
            return fromMessage.takeIf { file.remoteUniqueId.isBlank() || it.remote.uniqueId == file.remoteUniqueId }
        }
        if (file.telegramFileId == 0) return null
        return getFile(file.telegramFileId)?.takeIf { it.remote.uniqueId.isNotEmpty() && it.remote.uniqueId == file.remoteUniqueId }
    }

    private fun documentOf(message: TdApi.Message, uniqueId: String): TdApi.File? = when (val c = message.content) {
        is TdApi.MessageDocument -> c.document.document
        is TdApi.MessagePhoto -> c.photo.sizes.firstOrNull { it.photo.remote.uniqueId == uniqueId }?.photo
            ?: c.photo.sizes.maxByOrNull { it.width * it.height }?.photo
        is TdApi.MessageVideo -> c.video.video
        else -> null
    }

    private suspend fun getMessage(chatId: Long, messageId: Long): TdApi.Message? {
        if (chatId == 0L || messageId == 0L) return null
        return suspendCancellableCoroutine { cont ->
            telegramClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
                if (cont.isActive) cont.resume(result as? TdApi.Message)
            }
        }
    }

    private suspend fun getFile(fileId: Int): TdApi.File? =
        suspendCancellableCoroutine { cont ->
            telegramClient.send(TdApi.GetFile(fileId)) { result ->
                if (cont.isActive) cont.resume(result as? TdApi.File)
            }
        }

    private suspend fun downloadOriginal(fileId: Int): TdApi.File? =
        suspendCancellableCoroutine { cont ->
            telegramClient.send(TdApi.DownloadFile(fileId, DOWNLOAD_PRIORITY, 0, 0, true)) { result ->
                if (cont.isActive) cont.resume(result as? TdApi.File)
            }
            cont.invokeOnCancellation {
                // Scrolled away before it finished: stop the transfer and drop the partial file.
                if (!driveRepository.isUserRequestedFile(fileId)) {
                    telegramClient.send(TdApi.CancelDownloadFile(fileId, false)) {}
                }
            }
        }

    /**
     * Decrypts an encrypted file into a private temp file (deleted right after), and makes the
     * small preview from it: the picture itself, or a frame of the video. A file in a secure
     * folder that was never encrypted (sent from another app) is read as it is.
     */
    private suspend fun writeEncryptedPreview(file: DriveItem.File, sourcePath: String, target: File): Boolean {
        val tempDir = File(context.cacheDir, "enc_preview_tmp").apply { mkdirs() }
        val plain = File(tempDir, keyOf(file))
        try {
            if (secureSessionManager.decryptedPassword.value == null) {
                secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
            }
            val decrypted = try {
                driveKeyRing.decryptFile(File(sourcePath), plain)
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            val input = if (decrypted) plain.absolutePath else sourcePath
            return if (file.mimeType.lowercase().startsWith("video/")) writeVideoFrame(input, target) else writeSmallCopy(input, target)
        } finally {
            plain.delete()
        }
    }

    private fun writeVideoFrame(sourcePath: String, target: File): Boolean {
        val retriever = android.media.MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(sourcePath)
            retriever.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return false
        val shortSide = minOf(frame.width, frame.height)
        val scale = TARGET_SHORT_SIDE.toFloat() / shortSide.coerceAtLeast(1)
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true)
                .also { if (it !== frame) frame.recycle() }
        } else frame
        return saveJpeg(bitmap, target)
    }

    private fun saveJpeg(bitmap: Bitmap, target: File): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 86, out) }
        bitmap.recycle()
        if (tmp.length() == 0L) {
            tmp.delete()
            return false
        }
        if (target.exists()) target.delete()
        return tmp.renameTo(target)
    }

    private fun writeSmallCopy(sourcePath: String, target: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourcePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET_SHORT_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeFile(sourcePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false

        // Grid cells crop to a square-ish box, so the short side is what has to stay sharp.
        val shortSide = minOf(decoded.width, decoded.height)
        val scale = TARGET_SHORT_SIDE.toFloat() / shortSide
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded

        return saveJpeg(bitmap, target)
    }

    /** Keeps the newest previews up to [MAX_CACHE_BYTES]; the oldest are deleted first. */
    private fun trimCache() {
        try {
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            files.filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
            var total = files.filter { it.exists() }.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            for (f in files.filter { it.exists() }.sortedBy { it.lastModified() }) {
                if (total <= MAX_CACHE_BYTES * 3 / 4) break
                total -= f.length()
                f.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun keyOf(file: DriveItem.File): String =
        file.remoteUniqueId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun previewFile(file: DriveItem.File) = File(dir, keyOf(file) + if (file.isEncrypted) ".e.jpg" else ".jpg")

    companion object {
        private const val TAG = "SharpPreview"
        private const val MAX_PARALLEL = 3
        private const val DOWNLOAD_PRIORITY = 2
        private const val TARGET_SHORT_SIDE = 540
        /** Pictures above this size keep the normal thumbnail, so one grid never eats lots of data. */
        const val MAX_SOURCE_BYTES = 15L * 1024 * 1024
        /** Encrypted files must be downloaded whole once to make a preview: keep that bounded. */
        const val MAX_ENCRYPTED_IMAGE_BYTES = 30L * 1024 * 1024
        const val MAX_ENCRYPTED_VIDEO_BYTES = 80L * 1024 * 1024
        private const val MAX_CACHE_BYTES = 80L * 1024 * 1024
    }
}
