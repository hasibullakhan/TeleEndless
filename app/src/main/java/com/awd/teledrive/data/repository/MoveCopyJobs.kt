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
    val isStarred: Boolean = false,
    val mediaAlbumId: Long = 0L,
    val splitGroupId: String? = null,
    val totalParts: Int = 1,
    /** Per-item virtual folder override (used when copying/moving a whole nested folder tree). */
    val destVirtualId: String? = null,
    val errorKind: MoveCopyErrorKind? = null,
    val errorReason: String? = null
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
    val totalResumeCount: Int = 0,
    val lastLaunchProgressCount: Int = -1,
    val pausedDueToCrash: Boolean = false,
    val status: MoveCopyJobStatus = MoveCopyJobStatus.RUNNING,
    val pauseReason: String = "",
    val sourceChannelToOfferDelete: Long? = null,
    val sourceChannelName: String? = null,
    val zeroProgressResumes: Int = 0,
    /** Persisted exact epoch ms if this job was paused due to a >30m Telegram flood wait (Q2=A). */
    val floodUntilMs: Long = 0L
) {
    val totalCount: Int get() = items.size
    val doneCount: Int get() = items.count { it.state == MoveCopyItemState.DONE }
    val skippedCount: Int get() = items.count { it.state == MoveCopyItemState.SKIPPED }
    val awaitingDeleteCount: Int get() = items.count { it.state == MoveCopyItemState.COPIED_AWAITING_DELETE }
    /**
     * Smooth Q3=A confirmed copy count: includes confirmed destination copies (`DONE` +
     * `COPIED_AWAITING_DELETE`) so Move counts increment 1-2-3 on copy confirm without waiting
     * for batched source deletes. NEVER includes `SKIPPED`.
     */
    val confirmedCopyCount: Int get() = doneCount + awaitingDeleteCount
    /** Terminal item count (DONE + SKIPPED) used only for completion/remaining checks, never as doneCount. */
    val completedCount: Int get() = items.count { it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.SKIPPED }
    /** Internal progress counter for crash-loop detection (includes persisted awaiting-delete copies). */
    val progressUnits: Int get() = completedCount + awaitingDeleteCount
    /**
     * Display completed count (Q3=A): increments per item on copy confirm (`DONE` +
     * `COPIED_AWAITING_DELETE`); NEVER includes `SKIPPED`.
     */
    val displayCompletedCount: Int get() = confirmedCopyCount.coerceIn(0, totalCount)
    val totalBytes: Long get() = items.sumOf { it.size.coerceAtLeast(0L) }
    val doneBytes: Long get() = items.sumOf { if (it.state == MoveCopyItemState.DONE) it.size.coerceAtLeast(0L) else 0L }
    val displayDoneBytes: Long
        get() = items.sumOf {
            if (it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.COPIED_AWAITING_DELETE) {
                it.size.coerceAtLeast(0L)
            } else {
                0L
            }
        }
    /**
     * Beta.6 Copy/Move percentage rule: strictly by FILE COUNT (`floor(count * 100 / total)`),
     * capped at 99% while active or awaiting source deletes, and 100% ONLY when all items are
     * cleanly `DONE` with zero skips.
     */
    val fileCountPercentage: Int
        get() = when {
            isComplete && skippedCount == 0 && doneCount == totalCount && totalCount > 0 -> 100
            totalCount > 0 -> OperationProgressStore.floorCountPercent(displayCompletedCount, totalCount).coerceIn(0, 99)
            else -> 0
        }
    val sizePercentage: Int
        get() = when {
            isComplete && skippedCount == 0 && doneCount == totalCount && totalCount > 0 -> 100
            totalBytes > 0L -> OperationProgressStore.floorSizePercent(doneBytes, totalBytes).coerceIn(0, 99)
            else -> 0
        }
    val remainingCount: Int get() = totalCount - completedCount
    val isComplete: Boolean get() = items.all { it.state == MoveCopyItemState.DONE || it.state == MoveCopyItemState.SKIPPED }
    val isSameChatMove: Boolean get() = !isCopy && items.isNotEmpty() && items.all { it.sourceChatId == destChatId }

    fun effectiveDestVirtualIdFor(item: MoveCopyJobItem): String =
        item.destVirtualId?.ifBlank { destVirtualId } ?: destVirtualId

    fun skipReasonCounts(): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (item in items) {
            if (item.state == MoveCopyItemState.SKIPPED) {
                val reason = item.errorReason?.takeIf { it.isNotBlank() } ?: "Could not transfer"
                counts[reason] = (counts[reason] ?: 0) + 1
            }
        }
        return counts
    }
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
        COPY_OR_MOVE_SPLIT,
        SYNC_CAPTION,
        DELETE_CONFIRMED_SOURCE,
        COPY_OR_MOVE
    }

    const val MAX_FLOOD_WAIT_SEC: Int = Int.MAX_VALUE
    const val DEDUP_WINDOW_SLACK_SEC: Long = 120L
    const val MAX_NON_FLOOD_ATTEMPTS: Int = TelegramSendGate.MAX_NON_FLOOD_ATTEMPTS
    const val MAX_CONSECUTIVE_CRASH_RESUMES: Int = 2
    const val MAX_TOTAL_AUTO_RESUMES: Int = 3
    const val SAME_CHAT_CAPTION_WORKERS: Int = 2
    const val SAME_CHAT_INLINE_CAPTION_LIMIT: Int = 15
    const val MAX_FORWARD_BATCH_SIZE: Int = 10
    const val CHANNEL_FORWARD_BATCH_SIZE: Int = 10
    const val SAVED_MESSAGES_FORWARD_BATCH_SIZE: Int = 20
    const val PREFETCH_WINDOW_SIZE: Int = 20

    data class TransferProfile(val batchSize: Int, val workers: Int, val window: Int, val channelPacing: Boolean)

    fun profile(sourceChannel: Boolean, destChannel: Boolean, resumed: Boolean): TransferProfile = when {
        resumed -> TransferProfile(4, 1, 10, true)
        sourceChannel || destChannel -> TransferProfile(10, 2, 20, true)
        else -> TransferProfile(SAVED_MESSAGES_FORWARD_BATCH_SIZE, 2, PREFETCH_WINDOW_SIZE, true)
    }

    fun allowBatch(albumId: Long, protected: Boolean) = !protected

    fun alignedReply(expected: Int, returned: Int?) = expected > 0 && returned == expected

    /**
     * Truncates only descriptive text/filename to fit Telegram's 1024 UTF-16 code unit caption
     * limit while preserving `[TD_SPLIT|...]`, `[VF:...]`, `[OTIME:...]`, `[ENC]`, and `[EMPTY0]`
     * markers and never splitting UTF-16 surrogate pairs.
     */
    fun fitCaption(caption: String, fileName: String): String {
        return MoveCopyEngine.fitCaptionPreservingMarkers(caption, MoveCopyEngine.MAX_CAPTION_UTF16)
    }

    fun forwardBatchSize(destIsChannel: Boolean): Int =
        if (destIsChannel) CHANNEL_FORWARD_BATCH_SIZE else SAVED_MESSAGES_FORWARD_BATCH_SIZE

    /**
     * Same-chat Moves already commit folder placement atomically to Room + local prefs +
     * Telegram Cloud Manifest (`ItemMarks` + `fileMappings`) in a single RPC. For large batches,
     * running hundreds of `EditMessageCaption` RPCs hits Telegram's strict `editMessage` flood
     * ceiling after ~4–5 items and stalls an otherwise instant move.
     */
    fun shouldSkipBlockingSameChatCaptionSync(itemCount: Int): Boolean =
        itemCount > SAME_CHAT_INLINE_CAPTION_LIMIT

    /**
     * True when a source message can be copied via server-side `ForwardMessages(sendCopy = true,
     * removeCaption = false)` while `ItemMarks` + Cloud Manifest records the destination virtual
     * folder. Requires non-empty app caption, matching encryption marker, and unchanged display name.
     */
    fun canFastBatchForwardCaption(
        existingCaption: String,
        fileName: String,
        isEncrypted: Boolean
    ): Boolean {
        val trimmed = existingCaption.trim()
        if (trimmed.isEmpty()) return false
        val hasEncTag = trimmed.contains("[ENC]")
        if (hasEncTag != isEncrypted) return false
        val cleanExistingName = SplitCaption.stripMetadataTags(trimmed)
        if (cleanExistingName.isBlank()) return false
        val cleanTargetName = fileName.trim()
        if (cleanTargetName.isNotEmpty() && cleanExistingName != cleanTargetName) return false
        return true
    }

    data class ForwardChunkPlan(
        val sortedIndices: List<Int>,
        val sortedMessageIds: LongArray,
        val overflowSingleIndices: List<Int>
    )

    /**
     * TDLib `ForwardMessages` requires `messageIds` to be strictly increasing and unique.
     * Sorts [indices] ascending by source message ID and diverts any duplicate message IDs
     * to [ForwardChunkPlan.overflowSingleIndices] so the forward RPC can never fail with 400.
     */
    fun prepareForwardChunk(
        indices: List<Int>,
        messageIdOf: (Int) -> Long
    ): ForwardChunkPlan {
        if (indices.isEmpty()) {
            return ForwardChunkPlan(emptyList(), LongArray(0), emptyList())
        }
        val ordered = indices.sortedBy { messageIdOf(it) }
        val uniqueIndices = ArrayList<Int>(ordered.size)
        val uniqueIds = ArrayList<Long>(ordered.size)
        val overflow = ArrayList<Int>()
        var lastId = Long.MIN_VALUE
        for (idx in ordered) {
            val id = messageIdOf(idx)
            if (uniqueIds.isEmpty() || id > lastId) {
                uniqueIndices.add(idx)
                uniqueIds.add(id)
                lastId = id
            } else {
                overflow.add(idx)
            }
        }
        return ForwardChunkPlan(
            sortedIndices = uniqueIndices,
            sortedMessageIds = uniqueIds.toLongArray(),
            overflowSingleIndices = overflow
        )
    }

    data class CrossChatBatchCandidate(
        val index: Int,
        val sourceChatId: Long,
        val canBatchForward: Boolean,
        val hasPendingSentAt: Boolean = false,
        val mediaAlbumId: Long = 0L
    )

    sealed class CrossChatWorkUnit {
        data class AlbumForward(val sourceChatId: Long, val mediaAlbumId: Long, val indices: List<Int>) : CrossChatWorkUnit()
        data class BatchForward(val sourceChatId: Long, val indices: List<Int>) : CrossChatWorkUnit()
        data class SingleItem(val index: Int) : CrossChatWorkUnit()
    }

    /**
     * Groups cross-chat items into album-preserving and batch-forwarding work units:
     * 1. Album members sharing `(sourceChatId, mediaAlbumId != 0)` are ALWAYS grouped together
     *    in one [CrossChatWorkUnit.AlbumForward] (chunked at Telegram's 10-item album cap) so
     *    media albums are never torn apart across separate sends.
     * 2. Consecutive non-album items sharing `sourceChatId` with `canBatchForward && !hasPendingSentAt`
     *    are batched up to [maxBatchSize] into [CrossChatWorkUnit.BatchForward].
     * 3. Remaining items execute via [CrossChatWorkUnit.SingleItem].
     */
    fun planCrossChatBatches(
        candidates: List<CrossChatBatchCandidate>,
        maxBatchSize: Int = MAX_FORWARD_BATCH_SIZE
    ): List<CrossChatWorkUnit> {
        val cap = maxBatchSize.coerceAtLeast(1)
        val result = ArrayList<CrossChatWorkUnit>(candidates.size)
        val buffer = ArrayList<Int>(cap)
        var bufferChatId = 0L

        fun flushBuffer() {
            if (buffer.isEmpty()) return
            if (buffer.size >= 2) {
                result.add(CrossChatWorkUnit.BatchForward(bufferChatId, buffer.toList()))
            } else {
                result.add(CrossChatWorkUnit.SingleItem(buffer.first()))
            }
            buffer.clear()
            bufferChatId = 0L
        }

        // Pre-group album members by (sourceChatId, mediaAlbumId) so members remain intact
        // even if interleaved in the selection list.
        val albumMembers = LinkedHashMap<Pair<Long, Long>, MutableList<CrossChatBatchCandidate>>()
        for (c in candidates) {
            if (c.mediaAlbumId != 0L && !c.hasPendingSentAt) {
                albumMembers.getOrPut(c.sourceChatId to c.mediaAlbumId) { ArrayList() }.add(c)
            }
        }
        val emittedAlbums = HashSet<Pair<Long, Long>>()

        for (candidate in candidates) {
            if (candidate.mediaAlbumId != 0L && !candidate.hasPendingSentAt) {
                val albumKey = candidate.sourceChatId to candidate.mediaAlbumId
                val members = albumMembers[albumKey].orEmpty()
                if (members.size >= 2) {
                    if (emittedAlbums.add(albumKey)) {
                        flushBuffer()
                        members.chunked(MoveCopyEngine.TELEGRAM_MAX_ALBUM_SIZE).forEach { chunk ->
                            if (chunk.size >= 2) {
                                result.add(
                                    CrossChatWorkUnit.AlbumForward(
                                        sourceChatId = candidate.sourceChatId,
                                        mediaAlbumId = candidate.mediaAlbumId,
                                        indices = chunk.map { it.index }
                                    )
                                )
                            } else {
                                result.add(CrossChatWorkUnit.SingleItem(chunk.first().index))
                            }
                        }
                    }
                    continue
                }
            }
            if (!candidate.canBatchForward || candidate.hasPendingSentAt || cap < 2) {
                flushBuffer()
                result.add(CrossChatWorkUnit.SingleItem(candidate.index))
                continue
            }
            if (buffer.isNotEmpty() && (bufferChatId != candidate.sourceChatId || buffer.size >= cap)) {
                flushBuffer()
            }
            if (buffer.isEmpty()) {
                bufferChatId = candidate.sourceChatId
            }
            buffer.add(candidate.index)
        }
        flushBuffer()
        return result
    }

    sealed class ResumeLaunchDecision {
        data class Launch(val updatedJob: MoveCopyJob) : ResumeLaunchDecision()
        data class AbortCrashLoop(val updatedJob: MoveCopyJob) : ResumeLaunchDecision()
    }

    /**
     * Crash-loop circuit breaker evaluated right before auto-resuming an unfinished [MoveCopyJob].
     * - Caps total automatic resumes at [MAX_TOTAL_AUTO_RESUMES] even when partial progress was
     *   made before each crash, preventing infinite reopen-transfer-crash loops.
     * - Also aborts earlier after [MAX_CONSECUTIVE_CRASH_RESUMES] launches with zero progress.
     */
    fun evaluateResumeLaunch(job: MoveCopyJob): ResumeLaunchDecision {
        if (job.pausedDueToCrash || job.status == MoveCopyJobStatus.PAUSED_BY_USER || job.status == MoveCopyJobStatus.PAUSED_ERROR) {
            return ResumeLaunchDecision.AbortCrashLoop(job)
        }
        val currentProgress = job.progressUnits
        val madeProgress = job.lastLaunchProgressCount < 0 || currentProgress > job.lastLaunchProgressCount
        val nextZeroProgress = if (madeProgress) 0 else job.zeroProgressResumes + 1
        val nextTotalResumes = job.totalResumeCount + 1
        if (nextTotalResumes > MAX_TOTAL_AUTO_RESUMES) {
            return ResumeLaunchDecision.AbortCrashLoop(
                job.copy(
                    totalResumeCount = nextTotalResumes,
                    zeroProgressResumes = nextZeroProgress,
                    pausedDueToCrash = true,
                    status = MoveCopyJobStatus.PAUSED_ERROR,
                    pauseReason = "Paused after $MAX_TOTAL_AUTO_RESUMES interrupted attempts (${job.doneCount}/${job.totalCount} done)."
                )
            )
        }
        if (madeProgress) {
            return ResumeLaunchDecision.Launch(
                job.copy(
                    resumeLaunchCount = 1,
                    totalResumeCount = nextTotalResumes,
                    zeroProgressResumes = 0,
                    lastLaunchProgressCount = currentProgress,
                    pausedDueToCrash = false,
                    status = MoveCopyJobStatus.RUNNING,
                    pauseReason = ""
                )
            )
        }
        val nextCount = job.resumeLaunchCount + 1
        return if (nextCount > MAX_CONSECUTIVE_CRASH_RESUMES || nextZeroProgress > MAX_CONSECUTIVE_CRASH_RESUMES) {
            ResumeLaunchDecision.AbortCrashLoop(
                job.copy(
                    resumeLaunchCount = nextCount,
                    totalResumeCount = nextTotalResumes,
                    zeroProgressResumes = nextZeroProgress,
                    pausedDueToCrash = true,
                    status = MoveCopyJobStatus.PAUSED_ERROR,
                    pauseReason = "Paused after repeated interruptions with no progress (${job.doneCount}/${job.totalCount} done)."
                )
            )
        } else {
            ResumeLaunchDecision.Launch(
                job.copy(
                    resumeLaunchCount = nextCount,
                    totalResumeCount = nextTotalResumes,
                    zeroProgressResumes = nextZeroProgress,
                    lastLaunchProgressCount = currentProgress,
                    pausedDueToCrash = false,
                    status = MoveCopyJobStatus.RUNNING,
                    pauseReason = ""
                )
            )
        }
    }

    /**
     * Evaluates a user-initiated manual Resume from the Transfers recovery card.
     * Prevents infinite manual/crash loops by remembering consecutive zero-progress resumes:
     * if progress increased since last pause, resets zero-progress counter; otherwise allows one
     * more careful retry up to [MAX_CONSECUTIVE_CRASH_RESUMES + 1] before refusing with a report.
     */
    fun evaluateManualResume(job: MoveCopyJob): ResumeLaunchDecision {
        val currentProgress = job.progressUnits
        val madeProgress = job.lastLaunchProgressCount < 0 || currentProgress > job.lastLaunchProgressCount
        val nextZero = if (madeProgress) 0 else job.zeroProgressResumes + 1
        if (nextZero > MAX_CONSECUTIVE_CRASH_RESUMES + 1) {
            return ResumeLaunchDecision.AbortCrashLoop(
                job.copy(
                    zeroProgressResumes = nextZero,
                    pausedDueToCrash = true,
                    status = MoveCopyJobStatus.PAUSED_ERROR,
                    pauseReason = "Stopped after $nextZero zero-progress attempts. Remaining items stay safe at the source."
                )
            )
        }
        return ResumeLaunchDecision.Launch(
            job.copy(
                pausedDueToCrash = false,
                status = MoveCopyJobStatus.RUNNING,
                pauseReason = "",
                resumeLaunchCount = 1,
                totalResumeCount = job.totalResumeCount.coerceAtMost(MAX_TOTAL_AUTO_RESUMES - 1),
                zeroProgressResumes = nextZero,
                lastLaunchProgressCount = currentProgress
            )
        )
    }

    /**
     * Limits cross-chat sends into a Telegram channel folder conservatively while keeping Saved
     * Messages parallel.
     */
    fun crossChatWorkerCount(itemCount: Int, destIsChannel: Boolean): Int {
        if (itemCount <= 0) return 0
        return if (destIsChannel) minOf(2, itemCount) else minOf(4, itemCount)
    }

    enum class PacingProfile(
        val burstAllowance: Int,
        val baseIntervalMs: Long,
        val minIntervalMs: Long,
        val maxIntervalMs: Long
    ) {
        SAME_CHAT_CAPTION_EDIT(burstAllowance = 15, baseIntervalMs = 180L, minIntervalMs = 80L, maxIntervalMs = 1_500L),
        SAVED_MESSAGES_SEND(burstAllowance = 20, baseIntervalMs = 100L, minIntervalMs = 50L, maxIntervalMs = 1_500L),
        CHANNEL_SEND(burstAllowance = 12, baseIntervalMs = 250L, minIntervalMs = 100L, maxIntervalMs = 2_000L),
        BATCH_FORWARD_CHUNK(burstAllowance = 4, baseIntervalMs = 300L, minIntervalMs = 100L, maxIntervalMs = 2_500L)
    }

    /**
     * Thread-safe adaptive rate pacer for large Move & Copy batches.
     * Small batches run at full speed (0 ms delay during [PacingProfile.burstAllowance]),
     * while large batches space sends just under Telegram's anti-flood ceiling so TDLib
     * does not lock up for multi-minute silent flood waits.
     */
    class AdaptiveRatePacer(private val profile: PacingProfile) {
        private var dispatchedCount: Int = 0
        private var nextAllowedAtMs: Long = 0L
        private var intervalMs: Long = profile.baseIntervalMs
        private var fastStreak: Int = 0

        @Synchronized
        fun reserveDelayMs(nowMs: Long): Long {
            dispatchedCount++
            if (dispatchedCount <= profile.burstAllowance) {
                nextAllowedAtMs = maxOf(nextAllowedAtMs, nowMs)
                return 0L
            }
            val scheduledAt = maxOf(nowMs, nextAllowedAtMs)
            nextAllowedAtMs = scheduledAt + intervalMs
            return (scheduledAt - nowMs).coerceAtLeast(0L)
        }

        @Synchronized
        fun recordSuccess(latencyMs: Long) {
            when {
                latencyMs >= 3_500L -> {
                    fastStreak = 0
                    intervalMs = ((intervalMs * 135L) / 100L).coerceIn(profile.minIntervalMs, profile.maxIntervalMs)
                }
                latencyMs <= 1_500L -> {
                    fastStreak++
                    if (fastStreak >= 8) {
                        fastStreak = 0
                        intervalMs = ((intervalMs * 88L) / 100L).coerceIn(profile.minIntervalMs, profile.maxIntervalMs)
                    }
                }
                else -> {
                    fastStreak = 0
                }
            }
        }

        @Synchronized
        fun recordFloodWait() {
            fastStreak = 0
            intervalMs = ((intervalMs * 150L) / 100L).coerceIn(profile.minIntervalMs, profile.maxIntervalMs)
        }

        @Synchronized
        fun currentIntervalMs(): Long = intervalMs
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
            return if (!item.splitGroupId.isNullOrBlank()) {
                ResumeAction.COPY_OR_MOVE_SPLIT
            } else {
                ResumeAction.SKIP_UNSUPPORTED_SPLIT
            }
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
        if (norm.contains("CHAT NOT FOUND") || norm.contains("CHAT NOT LOADED") ||
            norm.contains("FLOOD") ||
            norm.contains("RETRY AFTER") ||
            norm.contains("TIMEOUT") ||
            norm.contains("NETWORK") ||
            norm.contains("FILE REFERENCE EXPIRED")
        ) {
            return false
        }
        if (code == 403 || code == 404) return true
        if (code == 400) {
            return norm.contains("MESSAGE ID INVALID") ||
                norm.contains("NOT FOUND") ||
                norm.contains("MESSAGE NOT MODIFIED") ||
                norm.contains("CHAT ID INVALID") ||
                norm.contains("CAN'T BE EDITED") ||
                norm.contains("CANT BE EDITED") ||
                norm.contains("CANNOT BE EDITED") ||
                norm.contains("CHAT WRITE FORBIDDEN") ||
                norm.contains("CHAT FORWARDS RESTRICTED") ||
                norm.contains("MESSAGE COPY FORBIDDEN") ||
                norm.contains("HAVE NO RIGHT") ||
                norm.contains("USER BANNED IN CHANNEL") ||
                norm.contains("CHANNEL PRIVATE") ||
                norm.contains("PEER ID INVALID") ||
                norm.contains("MEDIA EMPTY") ||
                norm.contains("FILE ID INVALID") ||
                norm.contains("PROTECTED CONTENT")
        }
        return false
    }

    /** True when Telegram says the caption already equals what we tried to set (counts as synced). */
    fun isMessageNotModified(code: Int, message: String?): Boolean {
        return code == 400 && message.orEmpty().contains("MESSAGE_NOT_MODIFIED", ignoreCase = true)
    }

    fun computeBackoffMs(attempt: Int, floodWaitSec: Int?): Long {
        if (floodWaitSec != null && floodWaitSec > 0) {
            return TelegramSendGate.computeFloodPauseSec(floodWaitSec, jitterSec = 2) * 1000L
        }
        return TelegramSendGate.computeNonFloodBackoffMs(attempt + 1, jitterMs = 0L)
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
