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
    val isSplit: Boolean = false,
    /** The source was starred: a cross-chat Move gives the new message the same star. */
    val isStarred: Boolean = false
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
    val items: List<MoveCopyJobItem>,
    val resumeLaunchCount: Int = 0,
    val lastLaunchProgressCount: Int = -1,
    val pausedDueToCrash: Boolean = false
) {
    val totalCount: Int get() = items.size
    val doneCount: Int get() = items.count { it.state == MoveCopyItemState.DONE }
    val skippedCount: Int get() = items.count { it.state == MoveCopyItemState.SKIPPED }
    val awaitingDeleteCount: Int get() = items.count { it.state == MoveCopyItemState.COPIED_AWAITING_DELETE }
    val completedCount: Int get() = items.count { it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.SKIPPED }
    val progressUnits: Int get() = completedCount + awaitingDeleteCount
    /**
     * Smooth 1-by-1 progress count for the UI banner/notification.
     * For cross-chat Moves, each item counts immediately once Telegram confirms the destination
     * copy ([MoveCopyItemState.COPIED_AWAITING_DELETE]), while clamping at `totalCount - 1` until
     * final confirmed source deletion finishes so 100% is reached only when the job truly ends.
     */
    val displayCompletedCount: Int
        get() {
            val copiedOrDone = completedCount + awaitingDeleteCount
            return if (awaitingDeleteCount > 0 && copiedOrDone >= totalCount) {
                (totalCount - 1).coerceAtLeast(0)
            } else {
                copiedOrDone.coerceIn(0, totalCount)
            }
        }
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
        val d = jobDir(job.jobId)
        if (!d.exists()) {
            d.mkdirs()
        }
        val payload = json.encodeToString(job)
        val tmp = File(d, "job.json.tmp")
        val target = File(d, "job.json")
        tmp.writeText(payload)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(payload)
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
    const val MAX_NON_FLOOD_ATTEMPTS: Int = 8
    const val MAX_CONSECUTIVE_CRASH_RESUMES: Int = 2

    sealed class ResumeLaunchDecision {
        data class Launch(val updatedJob: MoveCopyJob) : ResumeLaunchDecision()
        data class AbortCrashLoop(val updatedJob: MoveCopyJob) : ResumeLaunchDecision()
    }

    /**
     * Crash-loop circuit breaker evaluated right before auto-resuming an unfinished [MoveCopyJob].
     * - If progress advanced since the last launch, the crash counter resets to 1.
     * - If the app died repeatedly without advancing even 1 item past [MAX_CONSECUTIVE_CRASH_RESUMES],
     *   auto-resume aborts safely so the user is never trapped in an infinite reopen crash loop.
     */
    fun evaluateResumeLaunch(job: MoveCopyJob): ResumeLaunchDecision {
        if (job.pausedDueToCrash) {
            return ResumeLaunchDecision.AbortCrashLoop(job)
        }
        val currentProgress = job.progressUnits
        if (job.lastLaunchProgressCount < 0 || currentProgress > job.lastLaunchProgressCount) {
            return ResumeLaunchDecision.Launch(
                job.copy(
                    resumeLaunchCount = 1,
                    lastLaunchProgressCount = currentProgress,
                    pausedDueToCrash = false
                )
            )
        }
        val nextCount = job.resumeLaunchCount + 1
        return if (nextCount > MAX_CONSECUTIVE_CRASH_RESUMES) {
            ResumeLaunchDecision.AbortCrashLoop(
                job.copy(
                    resumeLaunchCount = nextCount,
                    pausedDueToCrash = true
                )
            )
        } else {
            ResumeLaunchDecision.Launch(
                job.copy(
                    resumeLaunchCount = nextCount,
                    lastLaunchProgressCount = currentProgress,
                    pausedDueToCrash = false
                )
            )
        }
    }

    /**
     * Limits cross-chat sends into a Telegram channel folder to 1 worker at a time to avoid
     * Telegram's strict channel rate-limits/duplicates while keeping Saved Messages parallel.
     */
    fun crossChatWorkerCount(itemCount: Int, destIsChannel: Boolean): Int {
        if (itemCount <= 0) return 0
        return if (destIsChannel) 1 else minOf(4, itemCount)
    }

    enum class CandidateSendState {
        SENT,
        PENDING,
        FAILED
    }

    enum class InterruptedCopyMatch {
        NO_MATCH,
        CONFIRMED_SENT,
        STILL_PENDING,
        FAILED_COPY
    }

    fun hasReachedAttemptCap(attempts: Int): Boolean = attempts >= MAX_NON_FLOOD_ATTEMPTS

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
     * (e.g., source message was already deleted, 404 not found, message can't be edited,
     * invalid message/chat id). Network/timeout/429/5xx/FILE_REFERENCE_EXPIRED are NEVER terminal.
     */
    fun isTerminalTelegramError(code: Int, message: String?): Boolean {
        if (code == 429 || code >= 500 || code <= 0) return false
        val raw = message.orEmpty().uppercase()
        val norm = raw.replace('_', ' ').replace('\u2019', '\'')
        if (norm.contains("FLOOD") ||
            norm.contains("RETRY AFTER") ||
            norm.contains("TIMEOUT") ||
            norm.contains("NETWORK") ||
            norm.contains("FILE REFERENCE EXPIRED")
        ) {
            return false
        }
        if (code == 404) return true
        if (code == 400) {
            return norm.contains("MESSAGE ID INVALID") ||
                norm.contains("NOT FOUND") ||
                norm.contains("MESSAGE NOT MODIFIED") ||
                norm.contains("CHAT ID INVALID") ||
                norm.contains("CAN'T BE EDITED") ||
                norm.contains("CANT BE EDITED") ||
                norm.contains("CANNOT BE EDITED")
        }
        return false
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
     * Classifies a candidate message in the destination chat against an interrupted in-flight
     * copy/move attempt. Only [CandidateSendState.SENT] (`sendingState == null`) counts as a
     * confirmed destination copy; pending copies must be awaited and failed copies must be deleted
     * and resent before a source message may ever be deleted.
     */
    fun classifyInterruptedDestinationCopy(
        item: MoveCopyJobItem,
        expectedCaption: String,
        candidateCaption: String,
        candidateDateSec: Long,
        candidateRemoteUniqueId: String?,
        candidateSendState: CandidateSendState
    ): InterruptedCopyMatch {
        if (item.sentAtMs <= 0L) return InterruptedCopyMatch.NO_MATCH
        val cutoffSec = (item.sentAtMs / 1000L) - DEDUP_WINDOW_SLACK_SEC
        if (candidateDateSec < cutoffSec) return InterruptedCopyMatch.NO_MATCH
        if (candidateCaption != expectedCaption) return InterruptedCopyMatch.NO_MATCH
        if (item.remoteUniqueId.isNotEmpty() && !candidateRemoteUniqueId.isNullOrEmpty() &&
            item.remoteUniqueId != candidateRemoteUniqueId
        ) {
            return InterruptedCopyMatch.NO_MATCH
        }
        return when (candidateSendState) {
            CandidateSendState.SENT -> InterruptedCopyMatch.CONFIRMED_SENT
            CandidateSendState.PENDING -> InterruptedCopyMatch.STILL_PENDING
            CandidateSendState.FAILED -> InterruptedCopyMatch.FAILED_COPY
        }
    }

    /**
     * Checks if a message already present in the destination chat is a CONFIRMED server copy
     * (`sendingState == null`) matching an interrupted in-flight copy/move attempt.
     */
    fun matchesInterruptedDestinationCopy(
        item: MoveCopyJobItem,
        expectedCaption: String,
        candidateCaption: String,
        candidateDateSec: Long,
        candidateRemoteUniqueId: String?,
        candidateSendState: CandidateSendState = CandidateSendState.SENT
    ): Boolean = classifyInterruptedDestinationCopy(
        item = item,
        expectedCaption = expectedCaption,
        candidateCaption = candidateCaption,
        candidateDateSec = candidateDateSec,
        candidateRemoteUniqueId = candidateRemoteUniqueId,
        candidateSendState = candidateSendState
    ) == InterruptedCopyMatch.CONFIRMED_SENT
}
