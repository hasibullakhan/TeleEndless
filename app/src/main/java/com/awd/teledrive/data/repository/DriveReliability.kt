package com.awd.teledrive.data.repository

import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.DriveRestoreStatus

internal data class SendKey(val slot: String, val chatId: Long, val messageId: Long)

internal fun uniqueDriveItems(items: List<DriveItem>) = items.distinctBy { it.uniqueKey }

internal data class PrimaryFile(val id: Long, val date: Int, val remoteId: String) {
    // Match immutable Telegram file identity, not just a reusable/editable message ID.
    fun receipt(canonicalId: Long, checksum: String) = "$canonicalId:$checksum:$id:$date:$remoteId"
}

internal fun previewFileAt(files: List<DriveItem.File>, page: Int) = files.getOrNull(page)

internal object VerificationPolicy {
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
