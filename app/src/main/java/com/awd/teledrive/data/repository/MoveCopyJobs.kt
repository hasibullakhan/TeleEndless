package com.awd.teledrive.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class MoveCopyItemState {
    PENDING,
    COPIED_AWAITING_DELETE,
    PENDING_CAPTION_SYNC,
    DONE,
    SKIPPED
}

/**
 * Durable per-file record inside a [MoveCopyJob].
 * Persisted atomically to disk so killing the app or losing network mid-batch
 * resumes every remaining item without data loss or duplicate copies.
 */
@Serializable
data class MoveCopyJobItem(
    val sourceChatId: Long,
    val sourceMessageId: Long,
    val sourceVirtualId: String = "0",
    val fileName: String,
    val size: Long,
    val mimeType: String,
    val isEncrypted: Boolean = false,
    val originalTimestamp: Long = 0L,
    val thumbnailPath: String? = null,
    val localPath: String? = null,
    val remoteUniqueId: String = "",
    val state: MoveCopyItemState = MoveCopyItemState.PENDING,
    val destMessageId: Long? = null,
    val attempts: Int = 0,
    val sentAtMs: Long = 0L,
    val isSplit: Boolean = false
)

@Serializable
data class MoveCopyJob(
    val jobId: String,
    val slot: String,
    val isCopy: Boolean,
    val destChatId: Long,
    val destVirtualId: String,
    val destLabel: String,
    val createdAt: Long,
    val sameChatBatchedLocally: Boolean = false,
    val items: List<MoveCopyJobItem>
) {
    val totalCount: Int get() = items.size
    val doneCount: Int get() = items.count { it.state == MoveCopyItemState.DONE }
    val skippedCount: Int get() = items.count { it.state == MoveCopyItemState.SKIPPED }
    val completedCount: Int get() = items.count { it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.SKIPPED }
    val remainingCount: Int get() = totalCount - completedCount
    val isComplete: Boolean get() = items.all { it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.SKIPPED }
    val isSameChatMove: Boolean get() = !isCopy && items.isNotEmpty() && items.all { it.sourceChatId == destChatId }
}

/**
 * Atomic JSON journal store for Home Drive Move & Copy jobs.
 * Lives in `noBackupFilesDir/move_copy_jobs/<jobId>/job.json` (zero Room schema changes).
 */
class MoveCopyJobStore(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun jobDir(jobId: String): File = File(dir, jobId)

    @Synchronized
    fun save(job: MoveCopyJob) {
        val d = jobDir(job.jobId).apply { mkdirs() }
        val tmp = File(d, "job.json.tmp")
        tmp.writeText(json.encodeToString(job))
        val target = File(d, "job.json")
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    @Synchronized
    fun load(jobId: String): MoveCopyJob? {
        val file = File(jobDir(jobId), "job.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<MoveCopyJob>(file.readText()) }.getOrNull()
    }

    @Synchronized
    fun update(jobId: String, change: (MoveCopyJob) -> MoveCopyJob): MoveCopyJob? {
        val current = load(jobId) ?: return null
        val updated = change(current)
        save(updated)
        return updated
    }

    @Synchronized
    fun loadAll(): List<MoveCopyJob> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { f -> load(f.name) }.sortedBy { it.createdAt }
    }

    @Synchronized
    fun loadForSlot(slot: String): List<MoveCopyJob> {
        val clean = slot.ifBlank { "default" }
        return loadAll().filter { it.slot.ifBlank { "default" } == clean }
    }

    @Synchronized
    fun delete(jobId: String) {
        jobDir(jobId).deleteRecursively()
    }

    @Synchronized
    fun deleteForSlot(slot: String) {
        loadForSlot(slot).forEach { delete(it.jobId) }
    }

    @Synchronized
    fun orphanDirs(): List<File> =
        dir.listFiles { f -> f.isDirectory && !File(f, "job.json").isFile }?.toList() ?: emptyList()
}

/**
 * Pure, unit-tested state-machine and retry helper for [MoveCopyJob].
 */
object MoveCopyQueuePlanner {

    enum class ResumeAction {
        SKIP_ALREADY_DONE,
        SKIP_UNSUPPORTED_SPLIT,
        SYNC_CAPTION,
        DELETE_CONFIRMED_SOURCE,
        COPY_OR_MOVE
    }

    const val MAX_FLOOD_WAIT_SEC: Int = 15 * 60
    const val DEDUP_WINDOW_SLACK_SEC: Long = 120L

    fun classifyItem(item: MoveCopyJobItem, isCopy: Boolean, destChatId: Long): ResumeAction {
        if (item.state == MoveCopyItemState.DONE || item.state == MoveCopyItemState.SKIPPED) {
            return ResumeAction.SKIP_ALREADY_DONE
        }
        if (item.state == MoveCopyItemState.PENDING_CAPTION_SYNC) {
            return ResumeAction.SYNC_CAPTION
        }
        if (item.state == MoveCopyItemState.COPIED_AWAITING_DELETE) {
            return ResumeAction.DELETE_CONFIRMED_SOURCE
        }
        // PENDING item
        val isSameChatMove = !isCopy && item.sourceChatId == destChatId
        if (isSameChatMove) {
            return ResumeAction.SYNC_CAPTION
        }
        if (item.isSplit) {
            return ResumeAction.SKIP_UNSUPPORTED_SPLIT
        }
        return ResumeAction.COPY_OR_MOVE
    }

    /**
     * Two-phase commit rule:
     * - Copy finishes immediately once Telegram confirms the destination message.
     * - Cross-chat Move transitions to [MoveCopyItemState.COPIED_AWAITING_DELETE] so the source
     *   is deleted only AFTER destination confirmation and never re-copied if interrupted before delete.
     */
    fun nextStateAfterCopyConfirmed(isCopy: Boolean): MoveCopyItemState =
        if (isCopy) MoveCopyItemState.DONE else MoveCopyItemState.COPIED_AWAITING_DELETE

    /**
     * Permanent Telegram errors where retrying the exact same message cannot succeed
     * (e.g., source message was already deleted or invalid). Network/timeout/429/5xx are NEVER terminal.
     */
    fun isTerminalTelegramError(code: Int, message: String?): Boolean {
        if (code == 429 || code >= 500 || code <= 0) return false
        val msg = message.orEmpty().uppercase()
        if (msg.contains("FLOOD") || msg.contains("RETRY AFTER") || msg.contains("TIMEOUT") || msg.contains("NETWORK")) {
            return false
        }
        return code == 400 && (
            msg.contains("MESSAGE_ID_INVALID") ||
                msg.contains("MESSAGE_NOT_FOUND") ||
                msg.contains("MESSAGE_NOT_MODIFIED") ||
                msg.contains("CHAT_ID_INVALID") ||
                msg.contains("FILE_REFERENCE_EXPIRED").not() && msg.contains("MESSAGE_CANNOT_BE_EDITED")
            )
    }

    /** True when Telegram says the caption already equals what we tried to set (counts as synced). */
    fun isMessageNotModified(code: Int, message: String?): Boolean {
        return code == 400 && message.orEmpty().contains("MESSAGE_NOT_MODIFIED", ignoreCase = true)
    }

    fun computeBackoffMs(attempt: Int, floodWaitSec: Int?): Long {
        if (floodWaitSec != null && floodWaitSec > 0) {
            return (floodWaitSec + 1).coerceIn(2, MAX_FLOOD_WAIT_SEC) * 1000L
        }
        val step = attempt.coerceIn(0, 5)
        return (1_500L shl step).coerceAtMost(25_000L)
    }

    /**
     * Checks if a message already present in the destination chat matches an interrupted in-flight
     * copy/move attempt (prevents creating duplicates when the app was killed right after SendMessage).
     */
    fun matchesInterruptedDestinationCopy(
        item: MoveCopyJobItem,
        expectedCaption: String,
        candidateCaption: String,
        candidateDateSec: Long,
        candidateRemoteUniqueId: String?
    ): Boolean {
        if (item.sentAtMs <= 0L) return false
        val cutoffSec = (item.sentAtMs / 1000L) - DEDUP_WINDOW_SLACK_SEC
        if (candidateDateSec < cutoffSec) return false
        if (candidateCaption != expectedCaption) return false
        if (item.remoteUniqueId.isNotEmpty() && !candidateRemoteUniqueId.isNullOrEmpty()) {
            return item.remoteUniqueId == candidateRemoteUniqueId
        }
        return true
    }
}
