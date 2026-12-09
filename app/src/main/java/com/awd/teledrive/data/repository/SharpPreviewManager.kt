package com.awd.teledrive.data.repository

import android.content.Context
import com.awd.teledrive.core.utils.VideoPreviewRanges
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Sharp grid previews for photos, videos and PDF files.
 *
 * Telegram keeps only a tiny thumbnail (at most 320 px, often 90 px) for files, so grids looked
 * blurry. For a file that is on screen (and the next ones in the open folder), this fetches what is
 * needed from Telegram, makes one small sharp picture (about 50-100 KB) in the app's cache folder
 * and deletes the download again:
 * - photos and PDF files: the file itself (PDF: the first page is drawn);
 * - videos: only the few MB that hold the first picture ([VideoPreviewRanges]), never the whole video;
 * - encrypted files: downloaded and decrypted once inside the app; the preview never leaves TeleNest.
 *
 * Several previews are made at the same time. A preview that failed (no network ...) is tried
 * again later. Files the user downloaded, opened or keeps offline are never deleted here.
 */
@Singleton
class SharpPreviewManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telegramClient: TelegramClient,
    private val driveRepository: DriveRepository,
    private val driveKeyRing: com.awd.teledrive.data.secure.DriveKeyRing,
    private val secureSessionManager: com.awd.teledrive.data.secure.SecureSessionManager,
    private val masterPasswordService: com.awd.teledrive.data.secure.MasterPasswordService,
    private val settingsRepository: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(MAX_PARALLEL)
    private val prefetchPermits = Semaphore(MAX_PREFETCH_PARALLEL)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    /** key -> time before which the preview is not tried again. */
    private val retryAfter = ConcurrentHashMap<String, Long>()
    @Volatile private var createdSinceTrim = 0
    @Volatile private var prefetchJob: Job? = null

    init {
        scope.launch {
            // Decrypted leftovers of an interrupted preview: never keep them.
            File(context.cacheDir, "enc_preview_tmp").deleteRecursively()
            trimCache()
        }
    }

    /** True for files that get a sharp preview. */
    fun isEligible(file: DriveItem.File): Boolean {
        if (file.splitGroupId != null || file.totalParts > 1 || file.telegramFileId == 0) return false
        if (file.remoteUniqueId.isBlank() || file.size <= 0L) return false
        val kind = PreviewImages.kindOf(file.mimeType, file.name) ?: return false
        if (file.isEncrypted) {
            return when (kind) {
                PreviewImages.Kind.VIDEO -> file.size <= MAX_ENCRYPTED_VIDEO_BYTES
                else -> file.size <= MAX_ENCRYPTED_FILE_BYTES
            }
        }
        return when (kind) {
            PreviewImages.Kind.VIDEO -> true // only a small part is downloaded
            else -> file.size <= MAX_SOURCE_BYTES
        }
    }

    /** The sharp copy if it already exists, without any network work. */
    fun cachedPreview(file: DriveItem.File): String? {
        if (!isEligible(file)) return null
        val f = previewFile(file)
        return if (f.exists() && f.length() > 0) f.absolutePath else null
    }

    /**
     * Returns the path of a sharp copy, creating it when needed. Cancelling the caller (the picture
     * scrolled off screen) also cancels the download, so only wanted pictures use data.
     */
    suspend fun loadPreview(file: DriveItem.File): String? = load(file, prefetch = false)

    /**
     * Makes previews for the first files of an opened folder in the background, so they are already
     * sharp when the user scrolls to them. A new folder replaces the previous list.
     */
    fun prefetch(files: List<DriveItem.File>) {
        val wanted = files.asSequence()
            .filter { isEligible(it) && !it.isEncrypted && cachedPreview(it) == null }
            .take(MAX_PREFETCH)
            .toList()
        prefetchJob?.cancel()
        if (wanted.isEmpty()) return
        prefetchJob = scope.launch {
            // Visible pictures go first: give them a moment to start.
            delay(400)
            wanted.forEach { file ->
                launch { prefetchPermits.withPermit { load(file, prefetch = true) } }
            }
        }
    }

    private suspend fun load(file: DriveItem.File, prefetch: Boolean): String? = withContext(Dispatchers.IO) {
        if (!isEligible(file)) return@withContext null
        val key = keyOf(file)
        cachedPreview(file)?.let { return@withContext it }
        if (System.currentTimeMillis() < (retryAfter[key] ?: 0L)) return@withContext null

        // Another cell is already making this preview: wait for it instead of downloading twice.
        while (!inFlight.add(key)) {
            delay(200)
            cachedPreview(file)?.let { return@withContext it }
            if (System.currentTimeMillis() < (retryAfter[key] ?: 0L)) return@withContext null
        }
        try {
            permits.withPermit {
                cachedPreview(file) ?: create(file, if (prefetch) PREFETCH_PRIORITY else VISIBLE_PRIORITY)
            }
        } finally {
            inFlight.remove(key)
        }
    }

    private fun failLater(file: DriveItem.File, delayMs: Long) {
        retryAfter[keyOf(file)] = System.currentTimeMillis() + delayMs
    }

    private suspend fun create(file: DriveItem.File, priority: Int): String? {
        val target = previewFile(file)
        val kind = PreviewImages.kindOf(file.mimeType, file.name) ?: return null

        // A complete copy already on the phone (opened before): use it, no network at all.
        val existingLocal = file.localPath?.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() && it.length() >= file.size }
        if (existingLocal != null && makeFrom(file, kind, existingLocal, target)) return finished(target)

        // TDLib file ids are only valid for one app run: a stored id can point at another file
        // after a restart. Resolve the file again from its message and check its unique id.
        val known = resolveCurrentFile(file) ?: run {
            failLater(file, RETRY_SHORT_MS)
            return null
        }
        val knownPath = known.local.path.takeIf { known.local.isDownloadingCompleted && it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
        if (knownPath != null) {
            // Already in Telegram's own cache (opened earlier): use it and leave it alone.
            return if (makeFrom(file, kind, knownPath, target)) finished(target) else {
                failLater(file, RETRY_LONG_MS)
                null
            }
        }
        if (known.local.isDownloadingActive) {
            // The user is downloading or watching it right now: never interfere, try again later.
            failLater(file, RETRY_SHORT_MS)
            return null
        }

        val fileId = known.id
        val downloadSlot = telegramClient.activeSlotId.value.ifBlank { "default" }
        var ok = false
        var networkFailed = false
        try {
            val source: File? = if (kind == PreviewImages.Kind.VIDEO && !file.isEncrypted) {
                downloadVideoStart(fileId, (known.size.takeIf { it > 0 } ?: known.expectedSize).takeIf { it > 0 } ?: file.size, priority)
            } else {
                downloadWhole(fileId, priority)
            }
            if (source == null) {
                networkFailed = true
            } else {
                ok = makeFrom(file, kind, source, target)
            }
        } finally {
            // The file was fetched only for this preview: remove it again so it takes no space,
            // unless the user opened, downloaded or kept this file meanwhile.
            withContext(NonCancellable) { releaseDownload(downloadSlot, fileId, file.remoteUniqueId) }
        }
        if (!ok) {
            failLater(file, if (networkFailed) RETRY_SHORT_MS else RETRY_LONG_MS)
            return null
        }
        return finished(target)
    }

    private fun finished(target: File): String {
        if (++createdSinceTrim >= 40) {
            createdSinceTrim = 0
            scope.launch { trimCache() }
        }
        return target.absolutePath
    }

    private suspend fun makeFrom(file: DriveItem.File, kind: PreviewImages.Kind, source: File, target: File): Boolean =
        if (file.isEncrypted) writeEncryptedPreview(file, kind, source, target) else PreviewImages.write(kind, source, target)

    private suspend fun releaseDownload(slot: String, fileId: Int, uniqueId: String) {
        // The user opened or downloaded this file meanwhile (Drive, Gallery viewer): leave it.
        if (driveRepository.isUserRequestedFile(fileId) || UserRequestedFiles.contains(fileId)) return
        telegramClient.sendToSlot(slot, TdApi.CancelDownloadFile(fileId, false)) {}
        telegramClient.sendToSlot(slot, TdApi.DeleteFile(fileId)) {}
        driveRepository.forgetTemporaryDownload(uniqueId)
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
        is TdApi.MessageAnimation -> c.animation.animation
        else -> null
    }

    private suspend fun getMessage(chatId: Long, messageId: Long): TdApi.Message? {
        if (chatId == 0L || messageId == 0L) return null
        return withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                telegramClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
                    if (cont.isActive) cont.resume(result as? TdApi.Message)
                }
            }
        }
    }

    private suspend fun getFile(fileId: Int): TdApi.File? = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            telegramClient.send(TdApi.GetFile(fileId)) { result ->
                if (cont.isActive) cont.resume(result as? TdApi.File)
            }
        }
    }

    /** Downloads the whole file; null when it did not finish in time or failed. */
    private suspend fun downloadWhole(fileId: Int, priority: Int): File? {
        val done = downloadRange(fileId, 0L, 0L, priority, WHOLE_TIMEOUT_MS) ?: return null
        return done.local.path.takeIf { done.local.isDownloadingCompleted && it.isNotEmpty() }?.let { File(it) }
    }

    /**
     * Downloads only the parts of a video that hold its first picture. Returns Telegram's partial
     * file (the missing parts are empty), or the complete file for small videos.
     */
    private suspend fun downloadVideoStart(fileId: Int, size: Long, priority: Int): File? {
        val probeLen = minOf(size, VideoPreviewRanges.PROBE_BYTES)
        val probe = downloadRange(fileId, 0L, probeLen, priority, RANGE_TIMEOUT_MS) ?: return null
        val path = probe.local.path.takeIf { it.isNotEmpty() }?.let { File(it) } ?: return null
        if (probe.local.isDownloadingCompleted) return path
        val head = runCatching {
            java.io.RandomAccessFile(path, "r").use { raf ->
                val buf = ByteArray(probeLen.toInt())
                raf.readFully(buf)
                buf
            }
        }.getOrNull() ?: return null
        val ranges = VideoPreviewRanges.plan(head, size) ?: return null
        var last: TdApi.File = probe
        for (r in ranges) {
            last = downloadRange(fileId, r.offset, r.length, priority, RANGE_TIMEOUT_MS) ?: return null
            if (last.local.isDownloadingCompleted) break
        }
        return last.local.path.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
    }

    /**
     * Asks Telegram for [length] bytes from [offset] (0 = to the end) and waits until they are
     * there. Cancelling stops the transfer.
     */
    private suspend fun downloadRange(fileId: Int, offset: Long, length: Long, priority: Int, timeoutMs: Long): TdApi.File? {
        telegramClient.send(TdApi.DownloadFile(fileId, priority, offset, length, false)) {}
        return withTimeoutOrNull(timeoutMs) {
            var result: TdApi.File? = null
            var stalled = 0
            while (result == null) {
                val f = getFile(fileId)
                if (f != null) {
                    val covered = f.local.downloadOffset <= offset &&
                        (f.local.downloadOffset + f.local.downloadedPrefixSize) >= (offset + length)
                    val enough = f.local.isDownloadingCompleted || (length > 0 && covered)
                    if (enough) {
                        result = f
                        break
                    }
                    if (!f.local.isDownloadingActive) {
                        // Stopped without the bytes (network, or a request that was replaced): ask again.
                        if (!f.local.canBeDownloaded) break
                        if (++stalled % 10 == 0) {
                            telegramClient.send(TdApi.DownloadFile(fileId, priority, offset, length, false)) {}
                        }
                    } else {
                        stalled = 0
                    }
                }
                delay(POLL_MS)
            }
            result
        }
    }

    /**
     * Decrypts an encrypted file into a private temp file (deleted right after), and makes the
     * small preview from it. A file in a secure folder that was never encrypted (sent from another
     * app) is read as it is.
     */
    private suspend fun writeEncryptedPreview(file: DriveItem.File, kind: PreviewImages.Kind, source: File, target: File): Boolean {
        val tempDir = File(context.cacheDir, "enc_preview_tmp").apply { mkdirs() }
        val plain = File(tempDir, keyOf(file))
        try {
            if (secureSessionManager.decryptedPassword.value == null) {
                secureSessionManager.setSessionPassword(masterPasswordService.getOrCreateDefaultPassword())
            }
            val decrypted = try {
                driveKeyRing.decryptFile(source, plain)
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            return PreviewImages.write(kind, if (decrypted) plain else source, target)
        } finally {
            plain.delete()
        }
    }

    /** Keeps the newest previews up to the cap; the oldest are deleted first. */
    private fun trimCache() {
        try {
            val dir = PreviewImages.dir(context)
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            files.filter { it.name.endsWith(".tmp") && System.currentTimeMillis() - it.lastModified() > 60_000L }.forEach { it.delete() }
            val cap = maxCacheBytes()
            var total = files.filter { it.exists() }.sumOf { it.length() }
            if (total <= cap) return
            for (f in files.filter { it.exists() }.sortedBy { it.lastModified() }) {
                if (total <= cap * 3 / 4) break
                total -= f.length()
                f.delete()
            }
        } catch (_: Exception) {
        }
    }

    /** About a third of the cache limit (60-300 MB): previews are what makes every grid look right. */
    private fun maxCacheBytes(): Long {
        val limit = settingsRepository.cacheSizeLimit.value
        if (limit <= 0L) return MAX_CACHE_BYTES
        return (limit * 3 / 10).coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES)
    }

    private fun keyOf(file: DriveItem.File): String = PreviewImages.keyOf(file.remoteUniqueId)

    private fun previewFile(file: DriveItem.File) = PreviewImages.fileFor(context, file.remoteUniqueId, file.isEncrypted)

    companion object {
        private const val TAG = "SharpPreview"
        private const val MAX_PARALLEL = 6
        private const val MAX_PREFETCH_PARALLEL = 2
        private const val MAX_PREFETCH = 36
        private const val VISIBLE_PRIORITY = 12
        private const val PREFETCH_PRIORITY = 4
        private const val POLL_MS = 150L
        private const val ANSWER_TIMEOUT_MS = 15_000L
        private const val RANGE_TIMEOUT_MS = 60_000L
        private const val WHOLE_TIMEOUT_MS = 180_000L
        private const val RETRY_SHORT_MS = 20_000L
        private const val RETRY_LONG_MS = 10 * 60_000L
        /** Photos and PDF files above this keep the normal thumbnail, so one grid never eats lots of data. */
        const val MAX_SOURCE_BYTES = 25L * 1024 * 1024
        /** Encrypted files must be downloaded whole once to make a preview: keep that bounded. */
        const val MAX_ENCRYPTED_FILE_BYTES = 30L * 1024 * 1024
        const val MAX_ENCRYPTED_VIDEO_BYTES = 80L * 1024 * 1024
        private const val MIN_CACHE_BYTES = 60L * 1024 * 1024
        private const val MAX_CACHE_BYTES = 300L * 1024 * 1024
    }
}
