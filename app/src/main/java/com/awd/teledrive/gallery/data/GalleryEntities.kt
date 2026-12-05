package com.awd.teledrive.gallery.data

import androidx.compose.runtime.Immutable
import androidx.room.Entity
import androidx.room.Index

/** Upload state of one phone photo/video in the Gallery Backup queue. */
object GalleryStatus {
    const val PENDING = "PENDING"
    /** All parts are being sent. Reconciled with the cloud index after a crash or restart. */
    const val UPLOADING = "UPLOADING"
    const val DONE = "DONE"
    /** Failed; retried automatically after [GalleryQueueEntity.nextAttemptAt] until the attempt limit. */
    const val FAILED = "FAILED"
    /** The original file (with its location data) could not be read, so it was not uploaded. */
    const val BLOCKED_ORIGINAL = "BLOCKED_ORIGINAL"
    /** The file disappeared from the phone before it was uploaded. Kept so it is not rescanned. */
    const val GONE = "GONE"
    /** Left out by the user's filters (media type, "only new"). Comes back when the filters change. */
    const val SKIPPED = "SKIPPED"
    /** The user deleted its cloud copy from the Gallery: the phone file stays and is never backed up again. */
    const val REMOVED = "REMOVED"
    /** A [REMOVED] item that is no longer on the phone; becomes [REMOVED] again if it comes back. */
    const val REMOVED_GONE = "REMOVED_GONE"
}

/**
 * One photo or video found on the phone (MediaStore), per account. The key is the storage volume
 * plus the MediaStore id, so the same file on two volumes or two same-named folders never collide.
 * Nothing here ever deletes or changes the original file.
 */
@Immutable
@Entity(
    tableName = "gallery_queue",
    primaryKeys = ["sourceKey"],
    indices = [
        Index(value = ["status", "nextAttemptAt"], name = "idx_gq_status"),
        Index(value = ["bucketKey"], name = "idx_gq_bucket"),
        Index(value = ["sha256"], name = "idx_gq_sha")
    ]
)
data class GalleryQueueEntity(
    val sourceKey: String,
    val volumeName: String,
    val mediaId: Long,
    val isVideo: Boolean,
    val bucketKey: String,
    val bucketName: String,
    val relativePath: String?,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val dateModifiedSec: Long,
    val dateAddedSec: Long,
    val status: String = GalleryStatus.PENDING,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0L,
    val lastError: String? = null,
    val sha256: String? = null,
    /** Split uploads: id shared by all parts, kept so an interrupted upload resumes with the missing parts. */
    val groupId: String? = null,
    val remoteChatId: Long = 0L,
    /** Comma separated message ids of the uploaded parts, in part order. */
    val remoteMessageIds: String? = null,
    val uploadedAt: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis(),
    val lastSeenScan: Long = 0L
)

/**
 * One Gallery file (or one part of a split file) that exists in the account's Gallery channel.
 * Rebuilt from the channel's message captions, so it survives a reinstall or a new phone.
 * Gallery items live only here: they never enter the Drive tables, Home, search or filters.
 */
@Immutable
@Entity(
    tableName = "gallery_remote",
    primaryKeys = ["chatId", "messageId"],
    indices = [
        Index(value = ["sha256"], name = "idx_gr_sha"),
        Index(value = ["groupId"], name = "idx_gr_group"),
        Index(value = ["telegramFileId"], name = "idx_gr_file")
    ]
)
data class GalleryRemoteEntity(
    val chatId: Long,
    val messageId: Long,
    val telegramFileId: Int,
    val remoteUniqueId: String?,
    val thumbnailFileId: Int?,
    val thumbnailPath: String? = null,
    val localPath: String? = null,
    val displayName: String,
    val mimeType: String,
    /** Size of this message's file (one part for split files). */
    val partSize: Long,
    /** Byte length of the whole original. */
    val byteLength: Long,
    val sha256: String?,
    val isVideo: Boolean,
    val captureSource: String,
    val captureLocalMs: Long?,
    val captureOffsetMin: Int?,
    val captureInstantMs: Long?,
    val fileModifiedMs: Long?,
    val partIndex: Int,
    val partCount: Int,
    val groupId: String?,
    /** When the message was sent (upload time). Never used for the Gallery timeline. */
    val uploadedAt: Long,
    val lastSeenRefresh: Long = 0L,
    /** Camera that took it (EXIF make/model), when the file said so. */
    val cameraModel: String? = null,
    /** Phone that backed it up. */
    val deviceModel: String? = null,
    /** Phone folder (album) it came from. */
    val folderName: String? = null
)

/** Light row for the Gallery grid. */
@Immutable
data class GalleryGridRow(
    val chatId: Long,
    val messageId: Long,
    val telegramFileId: Int,
    val remoteUniqueId: String?,
    val thumbnailFileId: Int?,
    val thumbnailPath: String?,
    val localPath: String?,
    val displayName: String,
    val mimeType: String,
    val byteLength: Long,
    val partSize: Long,
    val isVideo: Boolean,
    val captureSource: String,
    val captureLocalMs: Long?,
    val captureOffsetMin: Int?,
    val captureInstantMs: Long?,
    val fileModifiedMs: Long?,
    val partCount: Int,
    val groupId: String?,
    val sha256: String?,
    val uploadedAt: Long,
    val cameraModel: String?,
    val deviceModel: String?,
    val folderName: String?,
    /**
     * The same file on this phone (backed up from here), as "isVideo|mediaId|volume", for a sharp
     * local preview. Null when it was backed up from another phone or the queue does not know it.
     */
    val localKey: String?
) {
    val localIsVideo: Boolean get() = localKey?.substringBefore('|') == "1"
    val localMediaId: Long? get() = localKey?.split('|')?.getOrNull(1)?.toLongOrNull()
    val localVolume: String? get() = localKey?.split('|', limit = 3)?.getOrNull(2)
}

/** A photo/video on this phone that is not (yet) in the cloud, shown in the Gallery with a badge. */
@Immutable
data class GalleryLocalRow(
    val sourceKey: String,
    val volumeName: String,
    val mediaId: Long,
    val isVideo: Boolean,
    val bucketName: String,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val dateModifiedSec: Long,
    val status: String,
    val lastError: String?
)

data class GalleryStatusCount(val status: String, val count: Int)

data class GalleryBucketRow(val bucketKey: String, val count: Int)
