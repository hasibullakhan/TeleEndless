package com.awd.teledrive.data.repository

import android.content.Context
import android.util.Base64
import android.util.LruCache
import com.awd.teledrive.core.utils.VideoPreviewRanges
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.SecureSettings
import com.awd.teledrive.domain.model.DriveItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Sharp grid previews for photos, videos and PDF files.
 *
 * Security & multi-account guarantees (E-01):
 * - Plaintext files cache `.jpg` previews under `cache/sharp_previews/`.
 * - Encrypted `[ENC]` files NEVER write plaintext JPEG bytes to disk: previews are stored either
 *   in a bounded RAM `LruCache` or encrypted on disk via AES-256-GCM (`*.eprev`), and purged on
 *   startup, app lock, and permanent delete.
 * - All TDLib requests (`GetMessage`, `GetFile`, `DownloadFile`, `CancelDownloadFile`, `DeleteFile`)
 *   are routed strictly through the captured `downloadSlot` via `sendToSlot`.
 */
@Singleton
class SharpPreviewManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val telegramClient: TelegramClient,
    private val driveRepository: DriveRepository,
    private val driveKeyRing: com.awd.teledrive.data.secure.DriveKeyRing,
    private val secureSessionManager: com.awd.teledrive.data.secure.SecureSessionManager,
    private val masterPasswordService: com.awd.teledrive.data.secure.MasterPasswordService,
    private val secureSettings: SecureSettings,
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

    /** Bounded RAM cache for decrypted `[ENC]` preview JPEG bytes (never touches disk in plaintext). */
    private val encryptedRamCache = object : LruCache<String, ByteArray>(ENC_RAM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }

    /**
     * In-memory index of existing plaintext preview `.jpg` files (`key -> absolutePath`) so Compose
     * never performs synchronous `File.exists()` / `File.length()` syscalls on the main thread.
     */
    private val knownPlainPreviewPaths = ConcurrentHashMap<String, String>()

    private val previewKeyLock = Any()
    @Volatile private var cachedPreviewKey: ByteArray? = null

    init {
        scope.launch {
            // Wipe legacy plaintext `.e.jpg` files, enc_preview_tmp, and stale prev_dec_* on startup (E-01).
            purgeLegacyPlaintextAndTemps()
            trimCache()
            indexExistingPlainPreviews()
        }
    }

    private fun indexExistingPlainPreviews() {
        runCatching {
            val dir = PreviewImages.dir(context)
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".jpg") && !f.name.endsWith(".e.jpg") && f.length() > 0L) {
                    val key = f.name.removeSuffix(".jpg")
                    knownPlainPreviewPaths[key] = f.absolutePath
                }
            }
        }
    }

    private fun previewEncryptionKey(): ByteArray {
        cachedPreviewKey?.let { return it }
        synchronized(previewKeyLock) {
            cachedPreviewKey?.let { return it }
            val stored = secureSettings.getString(PREF_ENC_PREVIEW_KEY).orEmpty()
            val decoded = if (stored.isNotBlank()) {
                runCatching { Base64.decode(stored, Base64.NO_WRAP) }.getOrNull()?.takeIf { it.size == 32 }
            } else null
            val key = decoded ?: EncryptedPreviewCodec.generateKey().also { fresh ->
                secureSettings.saveString(PREF_ENC_PREVIEW_KEY, Base64.encodeToString(fresh, Base64.NO_WRAP))
            }
            cachedPreviewKey = key
            return key
        }
    }

    /** Purges legacy plaintext `.e.jpg` files and temporary decrypted files on startup. */
    private fun purgeLegacyPlaintextAndTemps() {
        runCatching {
            val sharpDir = File(context.cacheDir, CacheFiles.SHARP_DIR)
            if (sharpDir.isDirectory) {
                sharpDir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".e.jpg") || f.name.endsWith(".e.jpg.tmp")) {
                        f.delete()
                    }
                }
            }
            File(context.cacheDir, "enc_preview_tmp").deleteRecursively()
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("prev_dec_")) f.delete()
            }
        }
    }

    /** Purges ALL encrypted preview data from RAM and disk (called on app lock and logout). */
    fun purgeEncryptedPreviews() {
        encryptedRamCache.evictAll()
        PreviewImages.purgeEncryptedArtifacts(context)
    }

    /** Removes cached preview data for deleted files. */
    fun deletePreviewsFor(remoteUniqueIds: Collection<String>) {
        for (uid in remoteUniqueIds) {
            if (uid.isNotBlank()) {
                val key = PreviewImages.keyOf(uid)
                encryptedRamCache.remove(key)
                knownPlainPreviewPaths.remove(key)
            }
        }
        PreviewImages.deletePreviewsFor(context, remoteUniqueIds)
    }

    /** Encrypts and stores an upload-time preview for an `[ENC]` file without writing plaintext JPEG to disk. */
    fun storeEncryptedUploadPreview(uniqueId: String, kind: PreviewImages.Kind, plainSource: File) {
        val bytes = PreviewImages.encodeJpegBytes(kind, plainSource) ?: return
        val key = PreviewImages.keyOf(uniqueId)
        encryptedRamCache.put(key, bytes)
        val target = PreviewImages.fileFor(context, uniqueId, encrypted = true)
        EncryptedPreviewCodec.writeEncrypted(bytes, previewEncryptionKey(), target)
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

    /**
     * Plaintext file path for non-encrypted files ONLY (IO-thread disk check). Always returns null
     * for `[ENC]` files so no caller can ever receive a plaintext disk path for an encrypted preview.
     */
    fun cachedPreview(file: DriveItem.File): String? {
        if (file.isEncrypted || !isEligible(file)) return null
        val key = keyOf(file)
        val f = previewFile(file)
        return if (f.exists() && f.length() > 0L) {
            f.absolutePath.also { knownPlainPreviewPaths[key] = it }
        } else {
            knownPlainPreviewPaths.remove(key)
            null
        }
    }

    /**
     * Coil-ready model if already cached in memory (ZERO disk I/O or `File.exists()` on Main thread):
     * - Normal file: `String` path to `.jpg` from [knownPlainPreviewPaths]
     * - Encrypted `[ENC]` file: `ByteArray` decrypted in RAM (from RAM LRU cache only).
     */
    fun cachedPreviewModel(file: DriveItem.File): Any? {
        if (!isEligible(file)) return null
        val key = keyOf(file)
        if (file.isEncrypted) {
            return encryptedRamCache.get(key)
        }
        return knownPlainPreviewPaths[key]
    }

    /** Returns the path of a sharp copy for non-encrypted files. */
    suspend fun loadPreview(file: DriveItem.File): String? {
        if (file.isEncrypted) return null
        return loadModel(file, prefetch = false) as? String
    }

    /**
     * Returns a Coil-ready preview model (`String` path for normal files, in-memory `ByteArray`
     * for `[ENC]` files), creating it when needed.
     */
    suspend fun loadPreviewModel(file: DriveItem.File): Any? = loadModel(file, prefetch = false)

    /**
     * Makes previews for the first files of an opened folder in the background, so they are already
     * sharp when the user scrolls to them. A new folder replaces the previous list.
     * All filtering and disk checks happen on [Dispatchers.IO] — zero main-thread work.
     */
    fun prefetch(files: List<DriveItem.File>) {
        prefetchJob?.cancel()
        if (files.isEmpty()) return
        val boundedCandidates = if (files.size > MAX_PREFETCH_SCAN) files.subList(0, MAX_PREFETCH_SCAN) else files
        prefetchJob = scope.launch {
            delay(400)
            val wanted = boundedCandidates.asSequence()
                .filter { isEligible(it) && !it.isEncrypted && cachedPreview(it) == null }
                .take(MAX_PREFETCH)
                .toList()
            wanted.forEach { file ->
                launch { prefetchPermits.withPermit { loadModel(file, prefetch = true) } }
            }
        }
    }

    private suspend fun loadModel(file: DriveItem.File, prefetch: Boolean): Any? = withContext(Dispatchers.IO) {
        if (!isEligible(file)) return@withContext null
        val key = keyOf(file)
        readCachedModelIo(file)?.let { return@withContext it }
        if (System.currentTimeMillis() < (retryAfter[key] ?: 0L)) return@withContext null

        while (!inFlight.add(key)) {
            delay(200)
            readCachedModelIo(file)?.let { return@withContext it }
            if (System.currentTimeMillis() < (retryAfter[key] ?: 0L)) return@withContext null
        }
        try {
            permits.withPermit {
                readCachedModelIo(file) ?: create(file, if (prefetch) PREFETCH_PRIORITY else VISIBLE_PRIORITY)
            }
        } finally {
            inFlight.remove(key)
        }
    }

    private fun readCachedModelIo(file: DriveItem.File): Any? {
        if (!file.isEncrypted) return cachedPreview(file)
        val key = keyOf(file)
        encryptedRamCache.get(key)?.let { return it }
        val target = previewFile(file)
        val decrypted = EncryptedPreviewCodec.readDecrypted(target, previewEncryptionKey())
        if (decrypted != null) {
            encryptedRamCache.put(key, decrypted)
            return decrypted
        }
        return null
    }

    private fun failLater(file: DriveItem.File, delayMs: Long) {
        retryAfter[keyOf(file)] = System.currentTimeMillis() + delayMs
    }

    private suspend fun create(file: DriveItem.File, priority: Int): Any? {
        val target = previewFile(file)
        val kind = PreviewImages.kindOf(file.mimeType, file.name) ?: return null
        // Capture owning slot ONCE and route ALL TDLib calls through it (E-01 multi-account safety).
        val downloadSlot = telegramClient.activeSlotId.value.ifBlank { "default" }

        val existingLocal = file.localPath?.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() && it.length() >= file.size }
        if (existingLocal != null) {
            makeFrom(file, kind, existingLocal, target)?.let { return finished(it) }
        }

        val known = resolveCurrentFile(downloadSlot, file) ?: run {
            failLater(file, RETRY_SHORT_MS)
            return null
        }
        val knownPath = known.local.path.takeIf { known.local.isDownloadingCompleted && it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
        if (knownPath != null) {
            return makeFrom(file, kind, knownPath, target)?.let { finished(it) } ?: run {
                failLater(file, RETRY_LONG_MS)
                null
            }
        }
        if (known.local.isDownloadingActive) {
            failLater(file, RETRY_SHORT_MS)
            return null
        }

        val fileId = known.id
        var produced: Any? = null
        var networkFailed = false
        try {
            val source: File? = if (kind == PreviewImages.Kind.VIDEO && !file.isEncrypted) {
                downloadVideoStart(
                    slot = downloadSlot,
                    fileId = fileId,
                    size = (known.size.takeIf { it > 0 } ?: known.expectedSize).takeIf { it > 0 } ?: file.size,
                    priority = priority
                )
            } else {
                downloadWhole(downloadSlot, fileId, priority)
            }
            if (source == null) {
                networkFailed = true
            } else {
                produced = makeFrom(file, kind, source, target)
            }
        } finally {
            withContext(NonCancellable) { releaseDownload(downloadSlot, fileId, file.remoteUniqueId) }
        }
        if (produced == null) {
            failLater(file, if (networkFailed) RETRY_SHORT_MS else RETRY_LONG_MS)
            return null
        }
        return finished(produced)
    }

    private fun finished(model: Any): Any {
        if (++createdSinceTrim >= 40) {
            createdSinceTrim = 0
            scope.launch { trimCache() }
        }
        return model
    }

    private suspend fun makeFrom(file: DriveItem.File, kind: PreviewImages.Kind, source: File, target: File): Any? {
        return if (file.isEncrypted) {
            writeEncryptedPreview(file, kind, source, target)
        } else {
            if (PreviewImages.write(kind, source, target)) {
                target.absolutePath.also { knownPlainPreviewPaths[keyOf(file)] = it }
            } else null
        }
    }

    private suspend fun releaseDownload(slot: String, fileId: Int, uniqueId: String) {
        if (driveRepository.isUserRequestedFile(fileId) || UserRequestedFiles.contains(fileId)) return
        telegramClient.sendToSlot(slot, TdApi.CancelDownloadFile(fileId, false)) {}
        telegramClient.sendToSlot(slot, TdApi.DeleteFile(fileId)) {}
        driveRepository.forgetTemporaryDownload(uniqueId)
    }

    private suspend fun resolveCurrentFile(slot: String, file: DriveItem.File): TdApi.File? {
        val fromMessage = getMessage(slot, file.parentChatId, file.id)?.let { documentOf(it, file.remoteUniqueId) }
        if (fromMessage != null) {
            return fromMessage.takeIf { file.remoteUniqueId.isBlank() || it.remote.uniqueId == file.remoteUniqueId }
        }
        if (file.telegramFileId == 0) return null
        return getFile(slot, file.telegramFileId)?.takeIf { it.remote.uniqueId.isNotEmpty() && it.remote.uniqueId == file.remoteUniqueId }
    }

    private fun documentOf(message: TdApi.Message, uniqueId: String): TdApi.File? = when (val c = message.content) {
        is TdApi.MessageDocument -> c.document.document
        is TdApi.MessagePhoto -> c.photo.sizes.firstOrNull { it.photo.remote.uniqueId == uniqueId }?.photo
            ?: c.photo.sizes.maxByOrNull { it.width * it.height }?.photo
        is TdApi.MessageVideo -> c.video.video
        is TdApi.MessageAnimation -> c.animation.animation
        else -> null
    }

    private suspend fun getMessage(slot: String, chatId: Long, messageId: Long): TdApi.Message? {
        if (chatId == 0L || messageId == 0L) return null
        return withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                telegramClient.sendToSlot(slot, TdApi.GetMessage(chatId, messageId)) { result ->
                    if (cont.isActive) cont.resume(result as? TdApi.Message)
                }
            }
        }
    }

    private suspend fun getFile(slot: String, fileId: Int): TdApi.File? = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            telegramClient.sendToSlot(slot, TdApi.GetFile(fileId)) { result ->
                if (cont.isActive) cont.resume(result as? TdApi.File)
            }
        }
    }

    private suspend fun downloadWhole(slot: String, fileId: Int, priority: Int): File? {
        val done = downloadRange(slot, fileId, 0L, 0L, priority, WHOLE_TIMEOUT_MS) ?: return null
        return done.local.path.takeIf { done.local.isDownloadingCompleted && it.isNotEmpty() }?.let { File(it) }
    }

    private suspend fun downloadVideoStart(slot: String, fileId: Int, size: Long, priority: Int): File? {
        val probeLen = minOf(size, VideoPreviewRanges.PROBE_BYTES)
        val probe = downloadRange(slot, fileId, 0L, probeLen, priority, RANGE_TIMEOUT_MS) ?: return null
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
            last = downloadRange(slot, fileId, r.offset, r.length, priority, RANGE_TIMEOUT_MS) ?: return null
            if (last.local.isDownloadingCompleted) break
        }
        return last.local.path.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.exists() }
    }

    private suspend fun downloadRange(slot: String, fileId: Int, offset: Long, length: Long, priority: Int, timeoutMs: Long): TdApi.File? {
        telegramClient.sendToSlot(slot, TdApi.DownloadFile(fileId, priority, offset, length, false)) {}
        return withTimeoutOrNull(timeoutMs) {
            var result: TdApi.File? = null
            var stalled = 0
            while (result == null) {
                val f = getFile(slot, fileId)
                if (f != null) {
                    val covered = f.local.downloadOffset <= offset &&
                        (f.local.downloadOffset + f.local.downloadedPrefixSize) >= (offset + length)
                    val enough = f.local.isDownloadingCompleted || (length > 0 && covered)
                    if (enough) {
                        result = f
                        break
                    }
                    if (!f.local.isDownloadingActive) {
                        if (!f.local.canBeDownloaded) break
                        if (++stalled % 10 == 0) {
                            telegramClient.sendToSlot(slot, TdApi.DownloadFile(fileId, priority, offset, length, false)) {}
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
     * Decrypts an encrypted file into a private short-lived temp file (always deleted in `finally`),
     * encodes the thumbnail bytes in RAM, caches them in RAM, and writes AES-256-GCM ciphertext
     * (`*.eprev`) to disk — never plaintext JPEG bytes (E-01).
     */
    private suspend fun writeEncryptedPreview(
        file: DriveItem.File,
        kind: PreviewImages.Kind,
        source: File,
        target: File
    ): ByteArray? {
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
            } catch (_: Exception) {
                false
            }
            val jpegBytes = PreviewImages.encodeJpegBytes(kind, if (decrypted) plain else source) ?: return null
            encryptedRamCache.put(keyOf(file), jpegBytes)
            EncryptedPreviewCodec.writeEncrypted(jpegBytes, previewEncryptionKey(), target)
            return jpegBytes
        } finally {
            plain.delete()
        }
    }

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
                if (f.delete() && f.name.endsWith(".jpg")) {
                    knownPlainPreviewPaths.remove(f.name.removeSuffix(".jpg"))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun maxCacheBytes(): Long {
        val limit = settingsRepository.cacheSizeLimit.value
        if (limit <= 0L) return MAX_CACHE_BYTES
        return (limit * 3 / 10).coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES)
    }

    private fun keyOf(file: DriveItem.File): String = PreviewImages.keyOf(file.remoteUniqueId)

    private fun previewFile(file: DriveItem.File) = PreviewImages.fileFor(context, file.remoteUniqueId, file.isEncrypted)

    companion object {
        private const val TAG = "SharpPreview"
        private const val PREF_ENC_PREVIEW_KEY = "enc_preview_cache_key_v1"
        private const val ENC_RAM_CACHE_BYTES = 8 * 1024 * 1024 // 8 MB RAM cap
        private const val MAX_PARALLEL = 6
        private const val MAX_PREFETCH_PARALLEL = 2
        private const val MAX_PREFETCH = 36
        private const val MAX_PREFETCH_SCAN = 96
        private const val VISIBLE_PRIORITY = 12
        private const val PREFETCH_PRIORITY = 4
        private const val POLL_MS = 150L
        private const val ANSWER_TIMEOUT_MS = 15_000L
        private const val RANGE_TIMEOUT_MS = 60_000L
        private const val WHOLE_TIMEOUT_MS = 180_000L
        private const val RETRY_SHORT_MS = 20_000L
        private const val RETRY_LONG_MS = 10 * 60_000L
        const val MAX_SOURCE_BYTES = 25L * 1024 * 1024
        const val MAX_ENCRYPTED_FILE_BYTES = 30L * 1024 * 1024
        const val MAX_ENCRYPTED_VIDEO_BYTES = 80L * 1024 * 1024
        private const val MIN_CACHE_BYTES = 60L * 1024 * 1024
        private const val MAX_CACHE_BYTES = 300L * 1024 * 1024
    }
}
