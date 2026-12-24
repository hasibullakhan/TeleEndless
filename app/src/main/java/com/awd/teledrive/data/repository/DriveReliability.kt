package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.DriveRestoreStatus

data class SendKey(val slot: String, val chatId: Long, val messageId: Long)

/**
 * Placement-aware deduplication key so two distinct placements (different virtualParentId or
 * chatId) are never silently hidden, while true duplicate rows in the same placement are collapsed.
 */
internal fun placementKeyOf(item: DriveItem): String = when (item) {
    is DriveItem.Folder -> if (item.isVirtual) {
        "vf_${item.virtualId ?: item.id}_${item.virtualParentId ?: "0"}"
    } else {
        "folder_${item.parentChatId}_${item.telegramChatId}_${item.id}"
    }
    is DriveItem.File -> "file_${item.parentChatId}_${item.virtualParentId ?: "0"}_${item.id}"
}

internal fun uniqueDriveItems(items: List<DriveItem>): List<DriveItem> =
    items.distinctBy { placementKeyOf(it) }

internal data class PrimaryFile(val id: Long, val date: Int, val remoteId: String) {
    // Match immutable Telegram file identity, not just a reusable/editable message ID.
    fun receipt(canonicalId: Long, checksum: String) = "$canonicalId:$checksum:$id:$date:$remoteId"
}

internal fun previewFileAt(files: List<DriveItem.File>, page: Int) = files.getOrNull(page)

/** Typed result for permanent deletion (A-02) so UI never reports fake success. */
data class DeleteOperationResult(
    val deletedCount: Int = 0,
    val failedCount: Int = 0,
    val permissionDeniedChannels: List<String> = emptyList(),
    val blockedReason: String? = null
) {
    val isFullSuccess: Boolean
        get() = failedCount == 0 && blockedReason == null && permissionDeniedChannels.isEmpty()
}

/**
 * Pure verification evaluator for manifest / gallery-state discovery (C-02 / C-04).
 * Decides whether the newest valid manifest is trustworthy vs unverified due to network failure
 * or corrupt newest manifest, while isolating older corrupt/pending orphans.
 */
internal object ManifestVerificationEvaluator {
    enum class CandidateOutcome {
        VALID,
        PENDING_SENDING,
        NETWORK_DOWNLOAD_FAILED,
        CORRUPT_UNREADABLE
    }

    data class Evaluation(
        val verified: Boolean,
        val warningDetail: String,
        val corruptOrphanIds: Set<Long>
    )

    /**
     * Evaluates ordered-newest-first candidates discovered from Telegram.
     * - [discoveryRpcSucceeded] = false -> always unverified (network failure).
     * - [CandidateOutcome.PENDING_SENDING] is always ignored (never fails verification).
     * - If the newest non-pending candidate fails download -> unverified (network failure).
     * - If at least one valid newest manifest decoded cleanly, verifies even when older orphans are
     *   corrupt or discovery hit a page cap, returning corrupt orphan IDs for post-write cleanup.
     */
    fun evaluate(
        discoveryRpcSucceeded: Boolean,
        discoveryComplete: Boolean,
        orderedNewestFirst: List<Pair<Long, CandidateOutcome>>
    ): Evaluation {
        if (!discoveryRpcSucceeded) {
            return Evaluation(false, "Network error while checking Telegram state.", emptySet())
        }
        val nonPending = orderedNewestFirst.filter { it.second != CandidateOutcome.PENDING_SENDING }
        if (nonPending.isEmpty()) {
            return if (discoveryComplete) {
                Evaluation(true, "", emptySet())
            } else {
                Evaluation(false, "Could not finish scanning Saved Messages.", emptySet())
            }
        }
        val corruptOrphans = LinkedHashSet<Long>()
        var validCount = 0
        var olderDownloadFailed = 0
        for ((id, outcome) in nonPending) {
            when (outcome) {
                CandidateOutcome.VALID -> validCount++
                CandidateOutcome.NETWORK_DOWNLOAD_FAILED -> {
                    if (validCount == 0) {
                        return Evaluation(false, "Could not download latest manifest from Telegram.", emptySet())
                    }
                    olderDownloadFailed++
                }
                CandidateOutcome.CORRUPT_UNREADABLE -> corruptOrphans.add(id)
                CandidateOutcome.PENDING_SENDING -> Unit
            }
        }
        if (validCount == 0) {
            return Evaluation(false, "No readable manifest could be decoded.", corruptOrphans)
        }
        val warnings = ArrayList<String>()
        if (corruptOrphans.isNotEmpty()) {
            warnings.add("${corruptOrphans.size} older unreadable manifest(s) skipped")
        }
        if (olderDownloadFailed > 0) {
            warnings.add("$olderDownloadFailed older manifest(s) temporarily unreachable")
        }
        if (!discoveryComplete) {
            warnings.add("partial scan (newest state verified)")
        }
        return Evaluation(true, warnings.joinToString(" · "), corruptOrphans)
    }
}

internal object VerificationPolicy {
    const val FLOW_MAX_RETRIES = 3

    fun flowRetryBackoffMs(attempt: Long): Long = when (attempt) {
        0L -> 1_000L
        1L -> 3_000L
        else -> 8_000L
    }

    fun fresh(loaded: Boolean, verifiedAt: Long, now: Long) =
        loaded && verifiedAt > 0L && now - verifiedAt in 0L until 300_000L

    fun retrySeconds(attempt: Int) = when (attempt) {
        1 -> 5
        2 -> 15
        3 -> 30
        4 -> 60
        else -> 300
    }

    fun canRetry(foreground: Boolean, online: Boolean) = foreground && online

    // A later Telegram message alone cannot prove that a concurrent writer included the older state.
    fun superseded(old: PrimaryFile, newest: PrimaryFile, checksum: String, receipts: Set<String>) =
        old.remoteId.isNotBlank() && old.id < newest.id && old.date <= newest.date &&
            checksum.isNotBlank() && old.receipt(newest.id, checksum) in receipts
}

internal fun driveStateText(status: DriveRestoreStatus, time: String, detail: String): String {
    val label = when (status) {
        DriveRestoreStatus.Syncing -> "Verifying"
        is DriveRestoreStatus.Retrying -> "Retrying · attempt ${status.attempt} · ${status.nextRetrySec}s"
        else -> if (time.isNotBlank()) "Verified · $time" else "Not verified yet"
    }
    return listOf(label, detail).filter { it.isNotBlank() }.joinToString("\n")
}
