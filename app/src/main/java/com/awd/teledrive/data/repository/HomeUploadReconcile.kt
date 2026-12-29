package com.awd.teledrive.data.repository

/**
 * Pure, unit-tested reconciliation engine for uncertain Home upload confirmations (T-UPLOAD-03).
 *
 * When Telegram/TDLib replaces a temporary message ID with a final server message ID on slow or
 * unstable mobile connections, `GetMessage(chatId, tempId)` returns 404 before or without
 * `UpdateMessageSendSucceeded` waking the caller. Instead of falsely declaring "Upload failed"
 * (and letting retry create a duplicate copy), Home uploads transition to a neutral
 * [HomeIncomingPhase.CONFIRMING] state and reconcile against Room + recent chat history using
 * strict temporal/monotonic floors and content identifiers.
 */
object HomeUploadReconcile {

    /**
     * Bounded connected reconciliation probe delays after a 404 on a temporary message ID.
     * Cumulative connected wait: 3s, 8s, 15s, 30s, 60s, 90s (~90 seconds total).
     */
    val RECONCILE_DELAYS_MS: LongArray = longArrayOf(
        3_000L,
        5_000L,
        7_000L,
        15_000L,
        30_000L,
        30_000L
    )

    /** Clock-skew slack (seconds) when comparing Telegram server `msg.date` against attempt start. */
    const val CLOCK_SKEW_SLACK_SEC: Long = 120L

    /** Maximum `GetChatHistory` pages to walk during a single reconcile scan (handles sparse TDLib pages). */
    const val HISTORY_MAX_PAGES: Int = 15

    /** Minimum messages to inspect before stopping early on page count (still stops earlier on cutoff/empty). */
    const val HISTORY_TARGET_SCAN_COUNT: Int = 60

    enum class MatchConfidence {
        UNIQUE_ID,
        CAPTION_SIZE,
        FOLDER_NAME_SIZE
    }

    data class Target(
        val chatId: Long,
        val slot: String,
        val virtualFolderId: String,
        val fileName: String,
        val expectedCaption: String?,
        /** Exact byte size of the message payload sent to Telegram (encrypted size when [isEncrypted], 1L for [EMPTY0]). */
        val expectedByteSize: Long,
        val isEncrypted: Boolean,
        val remoteUniqueId: String? = null,
        val attemptStartedAtMs: Long,
        /** Highest confirmed message ID observed in [chatId] before `SendMessage` (0 if unknown). */
        val preSendMaxConfirmedMsgId: Long = 0L
    )

    data class Candidate(
        val messageId: Long,
        val chatId: Long,
        /** True only when Telegram confirmed the message (`sendingState == null`). */
        val isConfirmed: Boolean,
        val isFailed: Boolean = false,
        /** Telegram server date in epoch seconds (0 if unknown, e.g., Room entity using original file timestamp). */
        val dateSec: Long = 0L,
        val caption: String? = null,
        val fileName: String? = null,
        val virtualFolderId: String? = null,
        /** Resolved Telegram payload size: `maxOf(file.size, file.expectedSize)`. */
        val byteSize: Long = 0L,
        val remoteUniqueId: String? = null,
        val isEncrypted: Boolean = false
    )

    data class Match(
        val candidate: Candidate,
        val confidence: MatchConfidence
    )

    /**
     * Earliest Telegram server timestamp (epoch seconds) that can belong to [target].
     */
    fun cutoffDateSec(target: Target): Long =
        if (target.attemptStartedAtMs > 0L) (target.attemptStartedAtMs / 1000L) - CLOCK_SKEW_SLACK_SEC else 0L

    /**
     * Finds the highest-confidence confirmed [Candidate] that safely belongs to [target],
     * rejecting any pre-existing older copy via [Target.preSendMaxConfirmedMsgId] and [cutoffDateSec].
     */
    fun findBestMatch(target: Target, candidates: List<Candidate>): Match? {
        val cutoffSec = cutoffDateSec(target)
        val normTargetVf = IncomingUploadMatcher.normalizeVirtualFolder(target.virtualFolderId)
        val targetUnique = target.remoteUniqueId?.takeIf { it.isNotBlank() }
        val targetCaption = target.expectedCaption?.takeIf { it.isNotBlank() }

        var bestUnique: Candidate? = null
        var bestCaption: Candidate? = null
        var bestFolderNameSize: Candidate? = null

        for (c in candidates) {
            if (!c.isConfirmed || c.isFailed) continue
            if (c.chatId != target.chatId || c.messageId <= 0L) continue

            // Hard floor against matching pre-existing files from earlier uploads/sessions.
            if (target.preSendMaxConfirmedMsgId > 0L) {
                if (c.messageId <= target.preSendMaxConfirmedMsgId) continue
            } else if (cutoffSec > 0L && c.dateSec > 0L) {
                if (c.dateSec < cutoffSec) continue
            }

            // Secondary timestamp guard when both server date and attempt start are known.
            if (cutoffSec > 0L && c.dateSec > 0L && c.dateSec < cutoffSec) continue

            val normCandVf = c.virtualFolderId?.let { IncomingUploadMatcher.normalizeVirtualFolder(it) }
            val folderCompatible = when {
                normCandVf != null -> normCandVf == normTargetVf
                targetCaption != null && !c.caption.isNullOrBlank() -> c.caption == targetCaption
                normTargetVf == "0" -> true
                else -> false
            }

            // 1. Highest confidence: Telegram remoteUniqueId (AgAD...) + folder/caption compatibility.
            if (targetUnique != null &&
                !c.remoteUniqueId.isNullOrBlank() &&
                c.remoteUniqueId == targetUnique &&
                folderCompatible
            ) {
                if (bestUnique == null || c.messageId > bestUnique.messageId) {
                    bestUnique = c
                }
                continue
            }

            // 2. Exact caption match (already embeds [VF:...], [OTIME:...], [ENC], [EMPTY0]) + byte size.
            if (targetCaption != null && !c.caption.isNullOrBlank() && c.caption == targetCaption) {
                val sizeOk = when {
                    target.expectedByteSize <= 0L || c.byteSize <= 0L -> true
                    else -> c.byteSize == target.expectedByteSize
                }
                if (sizeOk && (bestCaption == null || c.messageId > bestCaption.messageId)) {
                    bestCaption = c
                }
                continue
            }

            // 3. Fallback for unencrypted Room/history rows without caption text: folder + exact filename + exact size.
            if (!target.isEncrypted &&
                !c.isEncrypted &&
                folderCompatible &&
                !c.fileName.isNullOrBlank() &&
                c.fileName == target.fileName &&
                target.expectedByteSize > 0L &&
                c.byteSize == target.expectedByteSize
            ) {
                if (bestFolderNameSize == null || c.messageId > bestFolderNameSize.messageId) {
                    bestFolderNameSize = c
                }
            }
        }

        return when {
            bestUnique != null -> Match(bestUnique, MatchConfidence.UNIQUE_ID)
            bestCaption != null -> Match(bestCaption, MatchConfidence.CAPTION_SIZE)
            bestFolderNameSize != null -> Match(bestFolderNameSize, MatchConfidence.FOLDER_NAME_SIZE)
            else -> null
        }
    }

    /**
     * Resolves the effective byte size of a Telegram file, preferring non-zero `size` or `expectedSize`.
     */
    fun effectiveTelegramFileSize(size: Long, expectedSize: Long): Long = maxOf(size, expectedSize).coerceAtLeast(0L)
}
