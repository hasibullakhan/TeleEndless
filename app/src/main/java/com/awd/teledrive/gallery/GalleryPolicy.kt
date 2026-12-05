package com.awd.teledrive.gallery

/**
 * Pure decision rules for Gallery Backup (no Android classes, unit tested on the JVM).
 */
object GalleryPolicy {

    /** Snapshot of the network the transfer would use right now. */
    data class NetworkState(
        val connected: Boolean,
        val wifi: Boolean,
        val ethernet: Boolean,
        val cellular: Boolean
    )

    enum class NetworkDecision { ALLOWED, WAIT_FOR_WIFI, WAIT_FOR_MOBILE, OFFLINE }

    /** Which networks Gallery Backup may use (its own setting, separate from Folder Sync). */
    enum class NetworkMode { WIFI_AND_MOBILE, WIFI_ONLY, MOBILE_ONLY }

    /**
     * "Wi-Fi only" means Wi-Fi (or a wired connection), never mobile data. An "unmetered" mobile
     * network is still mobile data, so the scheduler's UNMETERED constraint alone is not enough:
     * the active transport is checked as well. With Wi-Fi only off, any connected network is fine.
     */
    fun decide(wifiOnly: Boolean, net: NetworkState): NetworkDecision =
        decide(if (wifiOnly) NetworkMode.WIFI_ONLY else NetworkMode.WIFI_AND_MOBILE, net)

    /** "Mobile data only" uploads only over a cellular network, never over Wi-Fi or Ethernet. */
    fun decide(mode: NetworkMode, net: NetworkState): NetworkDecision {
        if (!net.connected) return NetworkDecision.OFFLINE
        return when (mode) {
            NetworkMode.WIFI_AND_MOBILE -> NetworkDecision.ALLOWED
            NetworkMode.WIFI_ONLY ->
                if ((net.wifi || net.ethernet) && !net.cellular) NetworkDecision.ALLOWED else NetworkDecision.WAIT_FOR_WIFI
            NetworkMode.MOBILE_ONLY ->
                if (net.cellular && !net.wifi && !net.ethernet) NetworkDecision.ALLOWED else NetworkDecision.WAIT_FOR_MOBILE
        }
    }

    /** Which kinds of media are backed up. */
    enum class MediaTypes {
        PHOTOS_AND_VIDEOS, PHOTOS_ONLY, VIDEOS_ONLY;

        fun includes(isVideo: Boolean): Boolean = when (this) {
            PHOTOS_AND_VIDEOS -> true
            PHOTOS_ONLY -> !isVideo
            VIDEOS_ONLY -> isVideo
        }
    }

    /**
     * True when an item is left out by the user's filters: a media type that is not backed up, or
     * (with "only new photos and videos") something already on the phone before [onlyNewSinceSec].
     * Skipped items are never deleted; changing the filters brings them back into the queue.
     */
    fun isSkipped(isVideo: Boolean, dateAddedSec: Long, types: MediaTypes, onlyNewSinceSec: Long): Boolean {
        if (!types.includes(isVideo)) return true
        return onlyNewSinceSec > 0L && dateAddedSec in 1 until onlyNewSinceSec
    }

    /** Upload speed in bytes per second from a moving window, or 0 when not known yet. */
    fun speedBytesPerSec(bytesDelta: Long, millisDelta: Long): Long =
        if (bytesDelta <= 0L || millisDelta <= 0L) 0L else bytesDelta * 1000L / millisDelta

    /** Seconds left at [bytesPerSec], or null when it cannot be estimated. */
    fun etaSeconds(remainingBytes: Long, bytesPerSec: Long): Long? =
        if (remainingBytes <= 0L || bytesPerSec <= 0L) null else (remainingBytes + bytesPerSec - 1) / bytesPerSec

    enum class FolderMode { SELECTED, ALL }

    /** Folder (bucket) selection. In ALL mode every accessible folder counts, also new ones. */
    data class FolderSelection(val mode: FolderMode, val selectedBucketKeys: Set<String>) {
        fun includes(bucketKey: String): Boolean = when (mode) {
            FolderMode.ALL -> true
            FolderMode.SELECTED -> bucketKey in selectedBucketKeys
        }
        val isEmpty: Boolean get() = mode == FolderMode.SELECTED && selectedBucketKeys.isEmpty()
    }

    /** Folder key that tells same-named folders apart: storage volume plus the folder's bucket id. */
    fun bucketKey(volumeName: String, bucketId: Long): String = "${volumeName.ifBlank { "external" }}|$bucketId"

    /** Source key of one media item: storage volume plus its MediaStore id. */
    fun sourceKey(volumeName: String, mediaId: Long): String = "${volumeName.ifBlank { "external" }}|$mediaId"

    const val MAX_AUTOMATIC_ATTEMPTS = 6

    /** Wait before the next automatic retry of a failed item: 1 min, 5 min, 30 min, 2 h, 6 h, 12 h. */
    fun retryDelayMs(attempts: Int): Long = when {
        attempts <= 1 -> 60_000L
        attempts == 2 -> 5 * 60_000L
        attempts == 3 -> 30 * 60_000L
        attempts == 4 -> 2 * 3_600_000L
        attempts == 5 -> 6 * 3_600_000L
        else -> 12 * 3_600_000L
    }

    /** Free space needed to stage an original before uploading it (file + 64 MB margin). */
    fun requiredStagingBytes(sizeBytes: Long): Long = sizeBytes + 64L * 1024 * 1024

    /**
     * True when an item recorded as backed up ([remoteMessageIds], comma separated) is no longer
     * fully in the chat's index after a complete read: one of its messages was deleted outside
     * TeleNest (Telegram app, another device, "Clear history"), or no message was recorded at all.
     */
    fun cloudCopyMissing(remoteMessageIds: String?, indexed: Set<Long>): Boolean {
        val ids = remoteMessageIds?.split(',')?.mapNotNull { it.trim().toLongOrNull() }.orEmpty()
        return ids.isEmpty() || ids.any { it !in indexed }
    }

    // ---- Gallery trash ------------------------------------------------------------------------

    /** How long a deleted Gallery item stays in the trash before it is deleted from the cloud. */
    const val TRASH_KEEP_MS: Long = 30L * 24 * 3_600_000L

    /** True when an item put in the trash at [trashedAt] is due to be deleted from the cloud. */
    fun isTrashExpired(trashedAt: Long, now: Long): Boolean = now - trashedAt >= TRASH_KEEP_MS

    /** Whole days left before the item is deleted from the cloud (at least 1 while it waits, 0 when due). */
    fun trashDaysLeft(trashedAt: Long, now: Long): Int {
        val left = TRASH_KEEP_MS - (now - trashedAt).coerceAtLeast(0L)
        if (left <= 0L) return 0
        val day = 24 * 3_600_000L
        return ((left + day - 1) / day).toInt()
    }

    // ---- duplicate copies -------------------------------------------------------------------

    /** One indexed Gallery message (a whole file or one part of a split file). */
    data class CopyPart(
        val chatId: Long,
        val messageId: Long,
        val sha256: String,
        val byteLength: Long,
        val partIndex: Int,
        val partCount: Int,
        val groupId: String?,
        val uploadedAt: Long
    )

    /**
     * Messages to delete so that every file (same SHA-256 and length) keeps exactly one complete
     * copy in the cloud: the oldest complete copy stays. Incomplete split copies are left alone, and
     * nothing is deleted for a file that has no complete copy.
     */
    fun duplicateMessages(parts: List<CopyPart>): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        for ((_, sameBytes) in parts.groupBy { it.sha256 to it.byteLength }) {
            // Each complete copy as its list of messages.
            val copies = ArrayList<List<CopyPart>>()
            sameBytes.filter { it.partCount <= 1 }.forEach { copies += listOf(it) }
            sameBytes.filter { it.partCount > 1 && it.groupId != null }
                .groupBy { it.chatId to it.groupId }
                .values.forEach { group ->
                    val n = group.first().partCount
                    val byIndex = group.groupBy { it.partIndex }
                    if ((0 until n).all { byIndex.containsKey(it) }) {
                        // One message per part; an extra message for the same part is a duplicate too.
                        copies += (0 until n).map { i -> byIndex.getValue(i).minBy { it.messageId } }
                        group.filter { p -> byIndex.getValue(p.partIndex).minBy { it.messageId } !== p }
                            .forEach { out += it.chatId to it.messageId }
                    }
                }
            if (copies.size <= 1) continue
            val keep = copies.minWith(compareBy<List<CopyPart>>({ c -> c.minOf { it.uploadedAt } }, { c -> c.minOf { it.messageId } }))
            copies.filter { it !== keep }.forEach { c -> c.forEach { out += it.chatId to it.messageId } }
        }
        return out
    }

    // ---- is the file on the phone right now ---------------------------------------------------

    /**
     * Compares queue rows with the media ids the phone has right now ([present]: finished files
     * that are not in the phone's trash). Returns the rows that left the phone and the rows that
     * came back. A row's cloud copy is never touched by this.
     */
    fun <T> presenceChanges(rows: List<T>, present: Set<Long>, mediaId: (T) -> Long, onPhone: (T) -> Boolean): Pair<List<T>, List<T>> {
        val left = ArrayList<T>()
        val back = ArrayList<T>()
        for (r in rows) {
            val there = mediaId(r) in present
            if (onPhone(r) && !there) left += r
            else if (!onPhone(r) && there) back += r
        }
        return left to back
    }

    /**
     * An empty answer from the phone while many files were there a moment ago is more likely a
     * media database that is being rebuilt than the user deleting everything: wait for the next check.
     */
    fun presenceAnswerTrusted(presentCount: Int, knownOnPhone: Int): Boolean =
        presentCount > 0 || knownOnPhone < PRESENCE_EMPTY_DOUBT

    private const val PRESENCE_EMPTY_DOUBT = 20

    /** Number of parts a file of [sizeBytes] is uploaded in, given the per-part limit. */
    fun partCount(sizeBytes: Long, partLimit: Long): Int {
        if (sizeBytes <= partLimit) return 1
        return ((sizeBytes + partLimit - 1) / partLimit).toInt()
    }

    /** Overall Gallery status, most important first. */
    enum class Overall {
        NOT_SET_UP,
        PAUSED,
        NO_PERMISSION,
        ORIGINAL_ACCESS_NEEDED,
        NO_FOLDERS,
        SIGNED_OUT,
        WAITING_FOR_WIFI,
        WAITING_FOR_MOBILE,
        WAITING_FOR_CHARGING,
        OFFLINE,
        BACKING_UP,
        PENDING,
        FAILED,
        UP_TO_DATE
    }

    data class StatusInput(
        val setupDone: Boolean,
        val enabled: Boolean,
        val hasMediaPermission: Boolean,
        val hasOriginalAccess: Boolean,
        val selectionEmpty: Boolean,
        val signedIn: Boolean,
        val network: NetworkDecision,
        val isRunning: Boolean,
        val pendingCount: Int,
        val failedCount: Int,
        val blockedOriginalCount: Int,
        val chargingOnly: Boolean = false,
        val charging: Boolean = true
    )

    fun overall(s: StatusInput): Overall = when {
        !s.setupDone -> Overall.NOT_SET_UP
        !s.enabled -> Overall.PAUSED
        !s.hasMediaPermission -> Overall.NO_PERMISSION
        !s.hasOriginalAccess || s.blockedOriginalCount > 0 -> Overall.ORIGINAL_ACCESS_NEEDED
        s.selectionEmpty -> Overall.NO_FOLDERS
        !s.signedIn -> Overall.SIGNED_OUT
        s.isRunning -> Overall.BACKING_UP
        s.pendingCount > 0 && s.network == NetworkDecision.WAIT_FOR_WIFI -> Overall.WAITING_FOR_WIFI
        s.pendingCount > 0 && s.network == NetworkDecision.WAIT_FOR_MOBILE -> Overall.WAITING_FOR_MOBILE
        s.pendingCount > 0 && s.network == NetworkDecision.OFFLINE -> Overall.OFFLINE
        s.pendingCount > 0 && s.chargingOnly && !s.charging -> Overall.WAITING_FOR_CHARGING
        s.pendingCount > 0 -> Overall.PENDING
        s.failedCount > 0 -> Overall.FAILED
        else -> Overall.UP_TO_DATE
    }
}
