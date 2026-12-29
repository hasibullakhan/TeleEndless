package com.awd.teledrive.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Immutable
import com.awd.teledrive.core.utils.FileUtils
import com.awd.teledrive.core.utils.SafeFileName
import com.awd.teledrive.ui.screens.home.FilterType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

enum class HomeIncomingPhase {
    WAITING,
    PREPARING,
    LOCKING,
    UPLOADING,
    CONFIRMING,
    UNCONFIRMED,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Lightweight descriptor for a picked or shared item before staging/upload starts.
 * Reading metadata from a [Uri] takes milliseconds so the upload confirm dialog opens immediately.
 */
sealed class PendingUploadSource {
    abstract val displayName: String
    abstract val sizeBytes: Long
    abstract val mimeType: String
    abstract val originalTimestampMillis: Long

    data class FromUri(
        val uri: Uri,
        override val displayName: String,
        override val sizeBytes: Long,
        override val mimeType: String,
        override val originalTimestampMillis: Long = 0L
    ) : PendingUploadSource()

    data class FromFile(
        val file: File,
        override val displayName: String,
        override val sizeBytes: Long = file.length(),
        override val mimeType: String = FileUtils.getMimeType(displayName),
        override val originalTimestampMillis: Long = 0L
    ) : PendingUploadSource()
}

@Immutable
data class HomeIncomingUpload(
    val id: String,
    val slot: String,
    val targetChatId: Long,
    val targetVirtualFolderId: String = "0",
    val fileName: String,
    val mimeType: String,
    val totalSize: Long,
    val encrypted: Boolean,
    val sendAsDirectMedia: Boolean = false,
    val phase: HomeIncomingPhase = HomeIncomingPhase.WAITING,
    val progress: Float = 0f,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val localThumbPath: String? = null,
    val transferKey: String? = null,
    val jobKey: String? = null,
    val splitGroupId: String? = null,
    val totalParts: Int = 1,
    val doneParts: Int = 0,
    val finalMessageId: Long? = null,
    val retryUri: String? = null,
    val retryFilePath: String? = null,
    val stagedFromUri: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** Monotonic user selection sequence preserving exact picker selection order across staging, queue, and Transfers. */
    val selectionOrder: Long = 0L,
    /** True ONLY after an explicit Telegram history reconcile proved the uncertain upload is absent (T-UPLOAD-03). */
    val verifiedAbsent: Boolean = false,
    /** Exact Telegram caption last sent for this upload (used to safely reconcile uncertain sends). */
    val expectedCaption: String? = null,
    /** Telegram `file.remote.uniqueId` (e.g. AgAD...) observed during upload for high-confidence reconcile. */
    val remoteUniqueId: String? = null,
    /** Exact payload byte size sent to Telegram (encrypted size when [encrypted], 1L for [EMPTY0]). */
    val sentByteSize: Long = 0L,
    /** Highest confirmed message ID in target chat before `SendMessage` (0 if unknown). */
    val preSendMaxConfirmedMsgId: Long = 0L,
    /** Wall-clock timestamp when the last send attempt started. */
    val attemptStartedAtMs: Long = 0L
) {
    val isActive: Boolean
        get() = phase == HomeIncomingPhase.WAITING ||
            phase == HomeIncomingPhase.PREPARING ||
            phase == HomeIncomingPhase.LOCKING ||
            phase == HomeIncomingPhase.UPLOADING ||
            phase == HomeIncomingPhase.CONFIRMING

    val isConfirming: Boolean
        get() = phase == HomeIncomingPhase.CONFIRMING

    val isUnconfirmed: Boolean
        get() = phase == HomeIncomingPhase.UNCONFIRMED

    val isTerminalFailureOrCancel: Boolean
        get() = phase == HomeIncomingPhase.FAILED || phase == HomeIncomingPhase.CANCELLED

    val hasRetrySource: Boolean
        get() = !retryUri.isNullOrBlank() || !retryFilePath.isNullOrBlank() || !splitGroupId.isNullOrBlank()

    /** Explicit retry is ONLY allowed on proven failures/cancels — NEVER while CONFIRMING or unverified UNCONFIRMED. */
    val canRetry: Boolean
        get() = isTerminalFailureOrCancel && hasRetrySource

    /** Explicit "Upload again" on an uncertain item is ONLY unlocked after reconcile proved absence from Telegram. */
    val canUploadAgainAfterVerifiedAbsent: Boolean
        get() = phase == HomeIncomingPhase.UNCONFIRMED && verifiedAbsent && hasRetrySource

    fun isApkFile(): Boolean =
        mimeType.equals("application/vnd.android.package-archive", ignoreCase = true) ||
            fileName.endsWith(".apk", ignoreCase = true)
}

/**
 * Pure matching, deduplication, and progress-scaling rules for [HomeIncomingUpload].
 * Unit-tested without Android dependencies.
 */
object IncomingUploadMatcher {

    fun normalizeSlot(slot: String?): String = slot?.ifBlank { "default" } ?: "default"

    fun normalizeVirtualFolder(virtualFolderId: String?): String =
        virtualFolderId?.ifBlank { "0" } ?: "0"

    fun normalizeChatId(chatId: Long?, savedMessagesChatId: Long): Long =
        if (chatId == null || chatId == 0L || (savedMessagesChatId != 0L && chatId == savedMessagesChatId)) {
            0L
        } else {
            chatId
        }

    fun matchesFolder(
        upload: HomeIncomingUpload,
        activeSlot: String,
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        savedMessagesChatId: Long
    ): Boolean {
        if (normalizeSlot(upload.slot) != normalizeSlot(activeSlot)) return false
        if (normalizeVirtualFolder(upload.targetVirtualFolderId) != normalizeVirtualFolder(currentVirtualFolderId)) {
            return false
        }
        val uploadChat = normalizeChatId(upload.targetChatId, savedMessagesChatId)
        val viewChat = normalizeChatId(currentFolderId, savedMessagesChatId)
        return uploadChat == viewChat
    }

    fun matchesQueryAndFilter(
        upload: HomeIncomingUpload,
        searchQuery: String,
        filterType: FilterType
    ): Boolean {
        if (searchQuery.isNotBlank() && !upload.fileName.contains(searchQuery, ignoreCase = true)) {
            return false
        }
        return when (filterType) {
            FilterType.ALL -> true
            FilterType.PHOTOS -> upload.mimeType.startsWith("image/", ignoreCase = true)
            FilterType.VIDEOS -> upload.mimeType.startsWith("video/", ignoreCase = true)
            FilterType.AUDIO -> upload.mimeType.startsWith("audio/", ignoreCase = true)
            FilterType.DOCUMENTS ->
                !upload.mimeType.startsWith("image/", ignoreCase = true) &&
                    !upload.mimeType.startsWith("video/", ignoreCase = true) &&
                    !upload.mimeType.startsWith("audio/", ignoreCase = true) &&
                    !upload.isApkFile()
            FilterType.APKS -> upload.isApkFile()
        }
    }

    /**
     * True once the confirmed Drive item is already present in the folder's real list, so the
     * placeholder can disappear on the exact same frame with zero flicker and zero duplicates.
     */
    fun isHandedOver(
        upload: HomeIncomingUpload,
        realFileIds: Set<Long>,
        completedSplitGroups: Set<String>
    ): Boolean {
        val msgId = upload.finalMessageId
        if (msgId != null && msgId != 0L && msgId in realFileIds) return true
        val splitGroup = upload.splitGroupId
        if (upload.phase == HomeIncomingPhase.COMPLETED && !splitGroup.isNullOrBlank() && splitGroup in completedSplitGroups) {
            return true
        }
        return false
    }

    fun visibleForFolder(
        uploads: List<HomeIncomingUpload>,
        activeSlot: String,
        currentFolderId: Long?,
        currentVirtualFolderId: String,
        savedMessagesChatId: Long,
        searchQuery: String,
        filterType: FilterType,
        realFileIds: Set<Long>,
        completedSplitGroups: Set<String>
    ): List<HomeIncomingUpload> = uploads
        .filter { upload ->
            upload.phase != HomeIncomingPhase.CANCELLED &&
                matchesFolder(upload, activeSlot, currentFolderId, currentVirtualFolderId, savedMessagesChatId) &&
                matchesQueryAndFilter(upload, searchQuery, filterType) &&
                !isHandedOver(upload, realFileIds, completedSplitGroups)
        }
        .sortedByDescending { it.createdAt }

    /** Only actively transferring uploads show a numeric percentage in the UI. */
    fun showsPercentage(phase: HomeIncomingPhase): Boolean = phase == HomeIncomingPhase.UPLOADING

    /**
     * Truthful upload progress mapping (0..1):
     * - WAITING / PREPARING / LOCKING are indeterminate pre-upload states (0f, no synthetic 5%/10%).
     * - UPLOADING reflects genuine TDLib upload bytes (0%..99%).
     * - 100% is reached only on Telegram confirmation.
     */
    fun scaledProgress(
        phase: HomeIncomingPhase,
        rawProgress: Float,
        encrypted: Boolean,
        stagedFromUri: Boolean
    ): Float {
        val clamped = rawProgress.coerceIn(0f, 1f)
        return when (phase) {
            HomeIncomingPhase.WAITING,
            HomeIncomingPhase.PREPARING,
            HomeIncomingPhase.LOCKING -> 0f
            HomeIncomingPhase.UPLOADING -> (clamped * 0.99f).coerceIn(0f, 0.99f)
            HomeIncomingPhase.CONFIRMING,
            HomeIncomingPhase.UNCONFIRMED -> 0.99f
            HomeIncomingPhase.COMPLETED -> 1f
            HomeIncomingPhase.FAILED, HomeIncomingPhase.CANCELLED -> clamped
        }
    }

    fun splitProgress(doneParts: Int, totalParts: Int, currentPartProgress: Float): Float {
        val total = totalParts.coerceAtLeast(1)
        val combined = (doneParts.coerceAtLeast(0).toFloat() + currentPartProgress.coerceIn(0f, 1f)) / total.toFloat()
        return (combined * 0.99f).coerceIn(0f, 0.99f)
    }

    /** Prefix for pre-enqueue Home incoming upload entries projected into TransfersScreen. */
    const val INCOMING_TRANSFER_KEY_PREFIX = "incoming:"

    fun incomingTransferKey(incomingId: String): String = "$INCOMING_TRANSFER_KEY_PREFIX$incomingId"

    fun parseIncomingTransferKey(key: String): String? =
        if (key.startsWith(INCOMING_TRANSFER_KEY_PREFIX)) key.removePrefix(INCOMING_TRANSFER_KEY_PREFIX) else null

    /**
     * Resolves [key] across TDLib remoteUniqueId migration aliases (cycle-safe, max 16 hops).
     */
    fun resolveAlias(key: String, aliases: Map<String, String>): String {
        var cur = key
        var hops = 0
        while (hops < 16) {
            val next = aliases[cur] ?: break
            if (next == cur) break
            cur = next
            hops++
        }
        return cur
    }

    /**
     * Returns active pre-enqueue Home uploads for [activeSlot] that do NOT yet have a backing
     * [com.awd.teledrive.data.model.TransferInfo] row (deduplicated through [aliases]), ordered
     * strictly by user selection order.
     */
    fun unboundActiveForTransfers(
        incoming: List<HomeIncomingUpload>,
        activeSlot: String,
        existingTransferKeys: Set<String>,
        aliases: Map<String, String>
    ): List<HomeIncomingUpload> {
        val normSlot = normalizeSlot(activeSlot)
        val resolvedExisting = HashSet<String>(existingTransferKeys.size)
        for (k in existingTransferKeys) {
            resolvedExisting.add(k)
            resolvedExisting.add(resolveAlias(k, aliases))
        }
        return incoming
            .filter { inc ->
                normalizeSlot(inc.slot) == normSlot &&
                    inc.isActive &&
                    run {
                        val tk = inc.transferKey
                        if (tk.isNullOrBlank()) true
                        else tk !in resolvedExisting && resolveAlias(tk, aliases) !in resolvedExisting
                    }
            }
            .sortedWith(
                compareBy<HomeIncomingUpload> { if (it.selectionOrder > 0L) it.selectionOrder else Long.MAX_VALUE }
                    .thenBy { it.createdAt }
            )
    }
}

/**
 * In-memory state holder for Home incoming upload placeholders, local thumbnail generation,
 * and temporary retry copies. Scoped per account slot so switching accounts never leaks items.
 */
@Singleton
class HomeIncomingUploadStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "HomeIncomingStore"
        private const val THUMBS_DIR = "incoming_thumbs"
        private const val RETRY_DIR = "incoming_retry"
        private const val THUMB_TIMEOUT_MS = 20_000L
        private const val HANDOVER_GRACE_MS = 5_000L
        private const val THUMB_SHORT_SIDE = 420
        private const val THUMB_JPEG_QUALITY = 82
        private const val THUMB_FLUSH_DELAY_MS = 150L
        private const val PROGRESS_MIN_INTERVAL_MS = 200L
        private const val PROGRESS_MIN_STEP = 0.02f
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val thumbSemaphore = Semaphore(2)
    private val pendingThumbUpdates = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastProgressEmitMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile
    private var thumbFlushJob: kotlinx.coroutines.Job? = null
    private val _uploads = MutableStateFlow<List<HomeIncomingUpload>>(emptyList())
    val uploads: StateFlow<List<HomeIncomingUpload>> = _uploads.asStateFlow()

    init {
        // Clean stale thumbnail files and legacy cacheDir retry copies left over from previous runs.
        // Durable retry copies live in noBackupFilesDir and are only swept once journals are loaded.
        scope.launch {
            runCatching { File(context.cacheDir, THUMBS_DIR).deleteRecursively() }
            runCatching { File(context.cacheDir, RETRY_DIR).deleteRecursively() }
        }
    }

    private fun thumbsDir(): File = File(context.cacheDir, THUMBS_DIR).apply { mkdirs() }
    private fun durableRetryRoot(): File = File(context.noBackupFilesDir, RETRY_DIR)
    private fun retryDirFor(id: String): File = File(durableRetryRoot(), sanitizeId(id))
    private fun thumbFileFor(id: String): File = File(thumbsDir(), "${sanitizeId(id)}.jpg")
    private fun sanitizeId(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    /** True when [file] lives inside a durable UploadJobStore or SplitUploadStore directory and must never be moved or deleted by retry preservation. */
    fun isJournalOwnedFile(file: File): Boolean {
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val uploadJobsRoot = runCatching { File(context.noBackupFilesDir, "upload_jobs").canonicalFile }.getOrNull()
        val splitJobsRoot = runCatching { File(context.noBackupFilesDir, "split_jobs").canonicalFile }.getOrNull()
        val targetPath = target.path
        if (uploadJobsRoot != null && (targetPath == uploadJobsRoot.path || targetPath.startsWith(uploadJobsRoot.path + File.separator))) {
            return true
        }
        if (splitJobsRoot != null && (targetPath == splitJobsRoot.path || targetPath.startsWith(splitJobsRoot.path + File.separator))) {
            return true
        }
        return false
    }

    /** Deletes only unreferenced subdirectories inside durable retry storage (safe at startup). */
    fun sweepUnreferencedRetryDirs(referencedFilePaths: Set<String>) {
        scope.launch {
            runCatching {
                val root = durableRetryRoot()
                if (!root.isDirectory) return@runCatching
                val activePaths = HashSet<String>(referencedFilePaths.size + _uploads.value.size)
                referencedFilePaths.forEach { p ->
                    runCatching { File(p).canonicalPath }.getOrNull()?.let { activePaths.add(it) }
                }
                _uploads.value.forEach { u ->
                    u.retryFilePath?.let { p ->
                        runCatching { File(p).canonicalPath }.getOrNull()?.let { activePaths.add(it) }
                    }
                }
                root.listFiles()?.forEach { sub ->
                    val subCanonical = runCatching { sub.canonicalPath }.getOrNull() ?: return@forEach
                    val stillReferenced = activePaths.any { ref ->
                        ref == subCanonical || ref.startsWith(subCanonical + File.separator)
                    }
                    if (!stillReferenced) {
                        sub.deleteRecursively()
                    }
                }
            }
        }
    }

    fun get(id: String): HomeIncomingUpload? = _uploads.value.firstOrNull { it.id == id }

    fun findByTransferKey(transferKey: String): HomeIncomingUpload? =
        _uploads.value.firstOrNull { it.transferKey == transferKey }

    fun findByJobKey(jobKey: String): HomeIncomingUpload? =
        _uploads.value.firstOrNull { it.jobKey == jobKey }

    fun findBySplitGroup(splitGroupId: String): HomeIncomingUpload? =
        _uploads.value.firstOrNull { it.splitGroupId == splitGroupId }

    fun addBatch(items: List<HomeIncomingUpload>) {
        if (items.isEmpty()) return
        _uploads.update { existing ->
            val existingIds = existing.map { it.id }.toSet()
            existing + items.filterNot { it.id in existingIds }
        }
    }

    fun upsert(item: HomeIncomingUpload) {
        _uploads.update { existing ->
            val idx = existing.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                existing.toMutableList().apply { set(idx, item) }
            } else {
                existing + item
            }
        }
    }

    fun update(id: String, transform: (HomeIncomingUpload) -> HomeIncomingUpload) {
        _uploads.update { existing ->
            val idx = existing.indexOfFirst { it.id == id }
            if (idx < 0) return@update existing
            val current = existing[idx]
            val updated = transform(current)
            if (updated == current) return@update existing
            existing.toMutableList().apply { set(idx, updated) }
        }
    }

    fun updateProgress(
        id: String,
        phase: HomeIncomingPhase,
        progress: Float,
        statusDetail: String? = null
    ) {
        val quantized = ((progress.coerceIn(0f, 1f) * 100f).toInt()) / 100f
        val nowMs = System.currentTimeMillis()
        var committed = false
        _uploads.update { existing ->
            val idx = existing.indexOfFirst { it.id == id }
            if (idx < 0) return@update existing
            val current = existing[idx]
            if (current.isTerminalFailureOrCancel || current.phase == HomeIncomingPhase.COMPLETED) {
                return@update existing
            }
            val nextProgress = when (phase) {
                HomeIncomingPhase.WAITING,
                HomeIncomingPhase.PREPARING,
                HomeIncomingPhase.LOCKING -> 0f
                HomeIncomingPhase.UPLOADING -> if (current.phase == HomeIncomingPhase.UPLOADING) {
                    maxOf(current.progress, quantized)
                } else {
                    quantized
                }
                else -> maxOf(current.progress, quantized)
            }
            val samePhaseAndDetail = current.phase == phase && current.statusDetail == statusDetail
            if (samePhaseAndDetail) {
                val delta = abs(current.progress - nextProgress)
                if (delta < 0.005f) return@update existing
                val lastEmit = lastProgressEmitMs[id] ?: 0L
                if (phase == HomeIncomingPhase.UPLOADING &&
                    delta < PROGRESS_MIN_STEP &&
                    nowMs - lastEmit < PROGRESS_MIN_INTERVAL_MS
                ) {
                    return@update existing
                }
            }
            committed = true
            existing.toMutableList().apply {
                set(
                    idx,
                    current.copy(
                        phase = phase,
                        progress = nextProgress,
                        statusDetail = statusDetail,
                        errorMessage = null
                    )
                )
            }
        }
        if (committed) {
            lastProgressEmitMs[id] = nowMs
        }
    }

    fun bindTransferKey(id: String, transferKey: String) {
        update(id) { it.copy(transferKey = transferKey) }
    }

    fun bindJobKey(id: String, jobKey: String) {
        update(id) { it.copy(jobKey = jobKey) }
    }

    fun bindSplitGroup(id: String, splitGroupId: String, totalParts: Int) {
        update(id) { it.copy(splitGroupId = splitGroupId, totalParts = totalParts) }
    }

    fun updateSplitParts(id: String, doneParts: Int, totalParts: Int, progress: Float, statusDetail: String?) {
        update(id) { current ->
            if (current.isTerminalFailureOrCancel || current.phase == HomeIncomingPhase.COMPLETED) current
            else current.copy(
                phase = HomeIncomingPhase.UPLOADING,
                doneParts = doneParts,
                totalParts = totalParts,
                progress = maxOf(current.progress, ((progress.coerceIn(0f, 0.99f) * 100f).toInt()) / 100f),
                statusDetail = statusDetail
            )
        }
    }

    fun markCompleted(id: String, finalMessageId: Long?, splitGroupId: String? = null) {
        update(id) { current ->
            current.copy(
                phase = HomeIncomingPhase.COMPLETED,
                progress = 1f,
                statusDetail = null,
                errorMessage = null,
                finalMessageId = finalMessageId ?: current.finalMessageId,
                splitGroupId = splitGroupId ?: current.splitGroupId
            )
        }
        // Clean retry copy immediately once Telegram confirmed the upload.
        scope.launch { runCatching { retryDirFor(id).deleteRecursively() } }
        // Fallback cleanup in case the user is viewing a different folder when confirmation arrives.
        scope.launch {
            delay(HANDOVER_GRACE_MS)
            val current = get(id)
            if (current?.phase == HomeIncomingPhase.COMPLETED) {
                remove(id)
            }
        }
    }

    fun markConfirming(id: String, statusDetail: String? = null) {
        update(id) { current ->
            if (current.phase == HomeIncomingPhase.CANCELLED || current.phase == HomeIncomingPhase.COMPLETED) {
                current
            } else {
                current.copy(
                    phase = HomeIncomingPhase.CONFIRMING,
                    progress = maxOf(current.progress, 0.99f),
                    statusDetail = statusDetail?.takeIf { it.isNotBlank() },
                    errorMessage = null,
                    verifiedAbsent = false
                )
            }
        }
    }

    fun markUnconfirmed(
        id: String,
        statusDetail: String? = null,
        verifiedAbsent: Boolean = false,
        retryFilePath: String? = null
    ) {
        update(id) { current ->
            if (current.phase == HomeIncomingPhase.CANCELLED || current.phase == HomeIncomingPhase.COMPLETED) {
                current
            } else {
                current.copy(
                    phase = HomeIncomingPhase.UNCONFIRMED,
                    progress = maxOf(current.progress, 0.99f),
                    statusDetail = statusDetail?.takeIf { it.isNotBlank() },
                    errorMessage = null,
                    verifiedAbsent = verifiedAbsent,
                    retryFilePath = retryFilePath ?: current.retryFilePath
                )
            }
        }
    }

    fun bindReconcileMetadata(
        id: String,
        expectedCaption: String?,
        sentByteSize: Long,
        preSendMaxConfirmedMsgId: Long,
        attemptStartedAtMs: Long,
        remoteUniqueId: String? = null
    ) {
        update(id) { current ->
            current.copy(
                expectedCaption = expectedCaption?.takeIf { it.isNotBlank() } ?: current.expectedCaption,
                sentByteSize = if (sentByteSize > 0L) sentByteSize else current.sentByteSize,
                preSendMaxConfirmedMsgId = if (preSendMaxConfirmedMsgId > 0L) preSendMaxConfirmedMsgId else current.preSendMaxConfirmedMsgId,
                attemptStartedAtMs = if (attemptStartedAtMs > 0L) attemptStartedAtMs else current.attemptStartedAtMs,
                remoteUniqueId = remoteUniqueId?.takeIf { it.isNotBlank() } ?: current.remoteUniqueId
            )
        }
    }

    /**
     * Reconciles any `CONFIRMING` or `UNCONFIRMED` incoming placeholder against a newly confirmed
     * Telegram message (e.g., from a late `UpdateMessageSendSucceeded`), returning the matched
     * incoming placeholder if one was resolved to [HomeIncomingPhase.COMPLETED].
     */
    fun resolveLateConfirmation(
        slot: String,
        candidate: HomeUploadReconcile.Candidate,
        savedMessagesChatId: Long
    ): HomeIncomingUpload? {
        if (!candidate.isConfirmed || candidate.isFailed || candidate.messageId <= 0L) return null
        val normSlot = IncomingUploadMatcher.normalizeSlot(slot)
        val normCandChat = IncomingUploadMatcher.normalizeChatId(candidate.chatId, savedMessagesChatId)
        val candidates = listOf(candidate)
        val matched = _uploads.value.firstOrNull { item ->
            (item.phase == HomeIncomingPhase.CONFIRMING || item.phase == HomeIncomingPhase.UNCONFIRMED) &&
                IncomingUploadMatcher.normalizeSlot(item.slot) == normSlot &&
                IncomingUploadMatcher.normalizeChatId(item.targetChatId, savedMessagesChatId) == normCandChat &&
                HomeUploadReconcile.findBestMatch(
                    target = HomeUploadReconcile.Target(
                        chatId = candidate.chatId,
                        slot = normSlot,
                        virtualFolderId = item.targetVirtualFolderId,
                        fileName = item.fileName,
                        expectedCaption = item.expectedCaption,
                        expectedByteSize = if (item.sentByteSize > 0L) item.sentByteSize else item.totalSize,
                        isEncrypted = item.encrypted,
                        remoteUniqueId = item.remoteUniqueId,
                        attemptStartedAtMs = if (item.attemptStartedAtMs > 0L) item.attemptStartedAtMs else item.createdAt,
                        preSendMaxConfirmedMsgId = item.preSendMaxConfirmedMsgId
                    ),
                    candidates = candidates
                ) != null
        } ?: return null
        markCompleted(matched.id, finalMessageId = candidate.messageId)
        return matched
    }

    fun markFailed(id: String, errorMessage: String?, retryFilePath: String? = null) {
        update(id) { current ->
            if (current.phase == HomeIncomingPhase.CANCELLED || current.phase == HomeIncomingPhase.COMPLETED) {
                current
            } else {
                current.copy(
                    phase = HomeIncomingPhase.FAILED,
                    statusDetail = null,
                    errorMessage = errorMessage?.takeIf { it.isNotBlank() },
                    verifiedAbsent = false,
                    retryFilePath = retryFilePath ?: current.retryFilePath
                )
            }
        }
    }

    /**
     * Removes a cancelled upload immediately from the folder list and cleans up its temporary
     * thumbnail/retry files. Already-completed uploads are left untouched for normal hand-over.
     */
    fun markCancelled(id: String, retryFilePath: String? = null) {
        var removed = false
        _uploads.update { existing ->
            val current = existing.firstOrNull { it.id == id } ?: return@update existing
            if (current.phase == HomeIncomingPhase.COMPLETED) {
                existing
            } else {
                removed = true
                existing.filterNot { it.id == id }
            }
        }
        if (removed) {
            scope.launch { cleanupFiles(id) }
        }
    }

    /** Removes every active or cancelled upload placeholder immediately and cleans up its temp files. */
    fun markAllActiveCancelled() {
        val removedIds = ArrayList<String>()
        _uploads.update { list ->
            list.filterNot { item ->
                val shouldRemove = item.isActive || item.phase == HomeIncomingPhase.CANCELLED
                if (shouldRemove) removedIds.add(item.id)
                shouldRemove
            }
        }
        if (removedIds.isNotEmpty()) {
            scope.launch {
                removedIds.forEach { cleanupFiles(it) }
            }
        }
    }

    fun resetForRetry(id: String) {
        update(id) { current ->
            current.copy(
                phase = HomeIncomingPhase.WAITING,
                progress = 0f,
                statusDetail = null,
                errorMessage = null,
                verifiedAbsent = false,
                transferKey = null,
                finalMessageId = null
            )
        }
    }

    fun onRealFilesObserved(slot: String, realFileIds: Set<Long>, completedSplitGroups: Set<String>) {
        if (realFileIds.isEmpty() && completedSplitGroups.isEmpty()) return
        val normalizedSlot = IncomingUploadMatcher.normalizeSlot(slot)
        val toClean = ArrayList<String>()
        _uploads.update { existing ->
            existing.filterNot { item ->
                val handedOver = IncomingUploadMatcher.normalizeSlot(item.slot) == normalizedSlot &&
                    IncomingUploadMatcher.isHandedOver(item, realFileIds, completedSplitGroups)
                if (handedOver) toClean.add(item.id)
                handedOver
            }
        }
        if (toClean.isNotEmpty()) {
            scope.launch {
                toClean.forEach { cleanupFiles(it) }
            }
        }
    }

    fun remove(id: String) {
        _uploads.update { existing -> existing.filterNot { it.id == id } }
        scope.launch { cleanupFiles(id) }
    }

    private fun cleanupFiles(id: String) {
        pendingThumbUpdates.remove(id)
        lastProgressEmitMs.remove(id)
        runCatching { thumbFileFor(id).delete() }
        runCatching { retryDirFor(id).deleteRecursively() }
    }

    private fun enqueueThumbUpdate(id: String, path: String) {
        pendingThumbUpdates[id] = path
        val existing = thumbFlushJob
        if (existing != null && existing.isActive) return
        thumbFlushJob = scope.launch {
            delay(THUMB_FLUSH_DELAY_MS)
            thumbFlushJob = null
            flushPendingThumbUpdates()
        }
    }

    private fun flushPendingThumbUpdates() {
        if (pendingThumbUpdates.isEmpty()) return
        val batch = HashMap<String, String>(pendingThumbUpdates.size)
        val iterator = pendingThumbUpdates.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            batch[entry.key] = entry.value
            iterator.remove()
        }
        if (batch.isEmpty()) return
        _uploads.update { existing ->
            var changed = false
            val updated = existing.map { item ->
                val thumb = batch[item.id]
                if (thumb != null && item.localThumbPath != thumb) {
                    changed = true
                    item.copy(localThumbPath = thumb)
                } else {
                    item
                }
            }
            if (changed) updated else existing
        }
    }

    /**
     * Preserves a local retry copy under `noBackupFilesDir/incoming_retry/<id>/` ONLY when the
     * file does NOT belong to an UploadJobStore or SplitUploadStore journal. Journal-owned files
     * stay in place inside their durable journal folder and are returned as-is.
     */
    fun preserveRetryFile(
        id: String,
        sourceFile: File,
        fileName: String,
        copyFromJournal: Boolean = false
    ): String? {
        if (!sourceFile.isFile) return null
        val journalOwned = isJournalOwnedFile(sourceFile)
        if (journalOwned && !copyFromJournal) {
            return sourceFile.absolutePath
        }
        return try {
            val dir = retryDirFor(id).apply { mkdirs() }
            val target = File(dir, SafeFileName.of(fileName))
            if (target.absolutePath == sourceFile.absolutePath) return target.absolutePath
            if (target.exists()) target.delete()
            if (!journalOwned && sourceFile.renameTo(target)) {
                sourceFile.parentFile?.let { p -> if (p.listFiles().isNullOrEmpty()) p.delete() }
                target.absolutePath
            } else if (FileUtils.freeBytes(dir) > sourceFile.length() + FileUtils.SPACE_RESERVE) {
                sourceFile.copyTo(target, overwrite = true)
                target.absolutePath
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not preserve retry copy for $id: ${e.message}")
            null
        }
    }

    /** Generates a local JPEG thumbnail in the background (bounded concurrency, 20 s timeout). */
    fun generateThumbnailAsync(
        id: String,
        sourceUri: Uri?,
        sourceFile: File?,
        mimeType: String,
        fileName: String
    ) {
        if (sourceFile != null && sourceFile.length() == 0L) return
        val resolvedMime = mimeType.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: FileUtils.getMimeType(fileName)
        val kind = PreviewImages.kindOf(resolvedMime, fileName) ?: return
        scope.launch {
            thumbSemaphore.withPermit {
                val existing = get(id) ?: return@withPermit
                if (sourceFile == null && existing.totalSize == 0L && existing.stagedFromUri) {
                    return@withPermit
                }
                if (!existing.localThumbPath.isNullOrBlank() && File(existing.localThumbPath).isFile) {
                    return@withPermit
                }
                val target = thumbFileFor(id)
                val ok = withTimeoutOrNull(THUMB_TIMEOUT_MS) {
                    try {
                        when {
                            sourceFile != null && sourceFile.isFile -> PreviewImages.write(kind, sourceFile, target)
                            sourceUri != null -> writeThumbFromUri(kind, sourceUri, target)
                            else -> false
                        }
                    } catch (e: OutOfMemoryError) {
                        false
                    } catch (e: Exception) {
                        Log.w(TAG, "Local thumbnail failed for $fileName: ${e.message}")
                        false
                    }
                } == true
                if (ok && target.isFile && get(id) != null) {
                    enqueueThumbUpdate(id, target.absolutePath)
                } else if (!ok) {
                    runCatching { target.delete() }
                }
            }
        }
    }

    private fun writeThumbFromUri(kind: PreviewImages.Kind, uri: Uri, target: File): Boolean = when (kind) {
        PreviewImages.Kind.IMAGE -> writeImageThumbFromUri(uri, target)
        PreviewImages.Kind.VIDEO -> writeVideoThumbFromUri(uri, target)
        PreviewImages.Kind.PDF -> writePdfThumbFromUri(uri, target)
    }

    private fun writeImageThumbFromUri(uri: Uri, target: File): Boolean {
        val decoded = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                ?: return@runCatching null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_SHORT_SIDE) sample *= 2
            val bmp = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return@runCatching null
            applyExifRotation(uri, bmp)
        }.getOrNull()
            ?: if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                runCatching {
                    context.contentResolver.loadThumbnail(
                        uri,
                        android.util.Size(THUMB_SHORT_SIDE, THUMB_SHORT_SIDE),
                        null
                    )
                }.getOrNull()
            } else {
                null
            }
            ?: return false
        return saveScaledJpeg(decoded, target)
    }

    private fun applyExifRotation(uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                android.media.ExifInterface(stream).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: android.media.ExifInterface.ORIENTATION_NORMAL
        val degrees = when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private fun writeVideoThumbFromUri(uri: Uri, target: File): Boolean {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return false
        return saveScaledJpeg(frame, target)
    }

    private fun writePdfThumbFromUri(uri: Uri, target: File): Boolean {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return false
                renderer.openPage(0).use { page ->
                    val w = THUMB_SHORT_SIDE
                    val h = (page.height.toFloat() / page.width.coerceAtLeast(1) * w).toInt().coerceIn(1, w * 2)
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return saveJpeg(bitmap, target)
                }
            }
        }
        return false
    }

    private fun saveScaledJpeg(src: Bitmap, target: File): Boolean {
        val shortSide = minOf(src.width, src.height).coerceAtLeast(1)
        val scale = THUMB_SHORT_SIDE.toFloat() / shortSide
        val out = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(1),
                (src.height * scale).toInt().coerceAtLeast(1),
                true
            ).also { if (it !== src) src.recycle() }
        } else {
            src
        }
        return saveJpeg(out, target)
    }

    private fun saveJpeg(bitmap: Bitmap, target: File): Boolean {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, out) }
            bitmap.recycle()
            if (tmp.length() == 0L) {
                tmp.delete()
                false
            } else {
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
        } catch (_: Exception) {
            runCatching { bitmap.recycle() }
            runCatching { tmp.delete() }
            false
        }
    }
}
