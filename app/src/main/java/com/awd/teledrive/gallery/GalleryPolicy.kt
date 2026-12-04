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

    enum class NetworkDecision { ALLOWED, WAIT_FOR_WIFI, OFFLINE }

    /**
     * "Wi-Fi only" means Wi-Fi (or a wired connection), never mobile data. An "unmetered" mobile
     * network is still mobile data, so the scheduler's UNMETERED constraint alone is not enough:
     * the active transport is checked as well. With Wi-Fi only off, any connected network is fine.
     */
    fun decide(wifiOnly: Boolean, net: NetworkState): NetworkDecision {
        if (!net.connected) return NetworkDecision.OFFLINE
        if (!wifiOnly) return NetworkDecision.ALLOWED
        return if ((net.wifi || net.ethernet) && !net.cellular) NetworkDecision.ALLOWED else NetworkDecision.WAIT_FOR_WIFI
    }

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
        val blockedOriginalCount: Int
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
        s.pendingCount > 0 && s.network == NetworkDecision.OFFLINE -> Overall.OFFLINE
        s.pendingCount > 0 -> Overall.PENDING
        s.failedCount > 0 -> Overall.FAILED
        else -> Overall.UP_TO_DATE
    }
}
