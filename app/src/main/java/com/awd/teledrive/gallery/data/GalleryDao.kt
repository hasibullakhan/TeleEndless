package com.awd.teledrive.gallery.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface GalleryDao {

    // ---- queue ---------------------------------------------------------------------------------

    @Query("SELECT * FROM gallery_queue WHERE sourceKey = :sourceKey")
    suspend fun getQueueItem(sourceKey: String): GalleryQueueEntity?

    @Query("SELECT * FROM gallery_queue WHERE sourceKey IN (:keys)")
    suspend fun getQueueItems(keys: List<String>): List<GalleryQueueEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertQueueIgnore(items: List<GalleryQueueEntity>)

    @Upsert
    suspend fun upsertQueue(item: GalleryQueueEntity)

    @Upsert
    suspend fun upsertQueueItems(items: List<GalleryQueueEntity>)

    /** Next items to upload: newest first, only those whose retry time has come. */
    @Query(
        """SELECT * FROM gallery_queue
           WHERE (status = 'PENDING' OR (status = 'FAILED' AND attempts < :maxAttempts AND nextAttemptAt <= :now))
           AND onPhone = 1 AND bucketKey IN (:buckets)
           ORDER BY CASE WHEN dateTakenMs > 0 THEN dateTakenMs ELSE dateModifiedSec * 1000 END DESC
           LIMIT :limit"""
    )
    suspend fun nextBatchSelected(buckets: List<String>, now: Long, maxAttempts: Int, limit: Int): List<GalleryQueueEntity>

    @Query(
        """SELECT * FROM gallery_queue
           WHERE (status = 'PENDING' OR (status = 'FAILED' AND attempts < :maxAttempts AND nextAttemptAt <= :now))
           AND onPhone = 1
           ORDER BY CASE WHEN dateTakenMs > 0 THEN dateTakenMs ELSE dateModifiedSec * 1000 END DESC
           LIMIT :limit"""
    )
    suspend fun nextBatchAll(now: Long, maxAttempts: Int, limit: Int): List<GalleryQueueEntity>

    @Query("SELECT * FROM gallery_queue WHERE status = 'UPLOADING'")
    suspend fun getUploading(): List<GalleryQueueEntity>

    @Query("SELECT * FROM gallery_queue WHERE status = :status")
    suspend fun getByStatus(status: String): List<GalleryQueueEntity>

    @Query("UPDATE gallery_queue SET status = 'PENDING', attempts = 0, nextAttemptAt = 0, lastError = NULL, updatedAt = :now WHERE status IN ('FAILED', 'BLOCKED_ORIGINAL')")
    suspend fun resetFailed(now: Long)

    @Query("UPDATE gallery_queue SET lastSeenScan = :scanId WHERE sourceKey IN (:keys)")
    suspend fun markSeen(keys: List<String>, scanId: Long)

    /** Items no longer on the phone that were never uploaded: mark gone (cloud copies are untouched). */
    @Query("UPDATE gallery_queue SET status = 'GONE', updatedAt = :now WHERE lastSeenScan < :scanId AND status IN ('PENDING', 'FAILED', 'BLOCKED_ORIGINAL') AND volumeName IN (:volumes)")
    suspend fun markUnseenGone(scanId: Long, volumes: List<String>, now: Long): Int

    /** Items whose cloud copy the user deleted and that left the phone: hidden, but still never re-uploaded. */
    @Query("UPDATE gallery_queue SET status = 'REMOVED_GONE', updatedAt = :now WHERE lastSeenScan < :scanId AND status = 'REMOVED' AND volumeName IN (:volumes)")
    suspend fun markUnseenRemovedGone(scanId: Long, volumes: List<String>, now: Long): Int

    /** True when the user deleted the cloud copy of a file with these bytes (do not upload it again). */
    @Query("SELECT COUNT(*) FROM gallery_queue WHERE sha256 = :sha AND status IN ('REMOVED', 'REMOVED_GONE')")
    suspend fun removedCount(sha: String): Int

    /** Applies the user's filters: items of a type that is not backed up, or older than "only new", are skipped. */
    @Query(
        """UPDATE gallery_queue SET status = 'SKIPPED', updatedAt = :now
           WHERE status IN ('PENDING', 'FAILED')
           AND ((:photos = 0 AND isVideo = 0) OR (:videos = 0 AND isVideo = 1) OR (:sinceSec > 0 AND dateAddedSec > 0 AND dateAddedSec < :sinceSec))"""
    )
    suspend fun skipFiltered(photos: Boolean, videos: Boolean, sinceSec: Long, now: Long): Int

    /** Brings skipped items back that the current filters include again. */
    @Query(
        """UPDATE gallery_queue SET status = 'PENDING', attempts = 0, nextAttemptAt = 0, lastError = NULL, updatedAt = :now
           WHERE status = 'SKIPPED'
           AND NOT ((:photos = 0 AND isVideo = 0) OR (:videos = 0 AND isVideo = 1) OR (:sinceSec > 0 AND dateAddedSec > 0 AND dateAddedSec < :sinceSec))"""
    )
    suspend fun unskipIncluded(photos: Boolean, videos: Boolean, sinceSec: Long, now: Long): Int

    /**
     * Phone items of the chosen folders that are not in the cloud yet (for the Gallery grid). Items
     * the user deleted or stopped backing up ([GalleryStatus.REMOVED]) and files no longer on the
     * phone are not shown.
     */
    @Query(
        """SELECT sourceKey, volumeName, mediaId, isVideo, bucketName, displayName, mimeType, sizeBytes,
                  dateTakenMs, dateModifiedSec, status, lastError, sha256
           FROM gallery_queue
           WHERE status IN ('PENDING', 'UPLOADING', 'FAILED', 'BLOCKED_ORIGINAL', 'SKIPPED')
           AND onPhone = 1
           AND (sha256 IS NULL OR sha256 NOT IN (SELECT t.sha256 FROM gallery_trash t WHERE t.sha256 IS NOT NULL))
           AND bucketKey IN (:buckets)"""
    )
    fun localNotBackedUpSelectedFlow(buckets: List<String>): Flow<List<GalleryLocalRow>>

    @Query(
        """SELECT sourceKey, volumeName, mediaId, isVideo, bucketName, displayName, mimeType, sizeBytes,
                  dateTakenMs, dateModifiedSec, status, lastError, sha256
           FROM gallery_queue
           WHERE status IN ('PENDING', 'UPLOADING', 'FAILED', 'BLOCKED_ORIGINAL', 'SKIPPED')
           AND onPhone = 1
           AND (sha256 IS NULL OR sha256 NOT IN (SELECT t.sha256 FROM gallery_trash t WHERE t.sha256 IS NOT NULL))"""
    )
    fun localNotBackedUpAllFlow(): Flow<List<GalleryLocalRow>>

    /** Bytes still to upload (pending + uploading + retryable failures), for the time estimate. */
    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM gallery_queue WHERE status IN ('PENDING', 'UPLOADING', 'FAILED') AND onPhone = 1")
    suspend fun remainingBytesAll(): Long

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM gallery_queue WHERE status IN ('PENDING', 'UPLOADING', 'FAILED') AND onPhone = 1 AND bucketKey IN (:buckets)")
    suspend fun remainingBytesSelected(buckets: List<String>): Long

    @Query("SELECT MAX(uploadedAt) FROM gallery_queue WHERE status = 'DONE'")
    fun lastBackupAtFlow(): Flow<Long?>

    @Query("SELECT status, COUNT(*) AS count FROM gallery_queue WHERE onPhone = 1 AND bucketKey IN (:buckets) GROUP BY status")
    fun statusCountsSelectedFlow(buckets: List<String>): Flow<List<GalleryStatusCount>>

    @Query("SELECT status, COUNT(*) AS count FROM gallery_queue WHERE onPhone = 1 GROUP BY status")
    fun statusCountsAllFlow(): Flow<List<GalleryStatusCount>>

    @Query("SELECT lastError FROM gallery_queue WHERE status = 'FAILED' AND lastError IS NOT NULL ORDER BY updatedAt DESC LIMIT 1")
    fun lastErrorFlow(): Flow<String?>

    @Query("SELECT COUNT(*) FROM gallery_queue")
    suspend fun queueSize(): Int

    // ---- phone presence ------------------------------------------------------------------------

    @Query("SELECT sourceKey, mediaId, onPhone FROM gallery_queue WHERE volumeName = :volume AND isVideo = :isVideo")
    suspend fun presenceRows(volume: String, isVideo: Boolean): List<GalleryPresenceRow>

    @Query("UPDATE gallery_queue SET onPhone = :onPhone WHERE sourceKey IN (:keys)")
    suspend fun setOnPhone(keys: List<String>, onPhone: Boolean)

    /** Files on a storage volume that is not mounted now (SD card taken out) are not on the phone. */
    @Query("UPDATE gallery_queue SET onPhone = 0 WHERE onPhone = 1 AND volumeName NOT IN (:volumes)")
    suspend fun markUnmountedVolumes(volumes: List<String>): Int

    // ---- "Backup stopped" list -----------------------------------------------------------------

    /** Phone items the user deleted in TeleNest or stopped backing up (shown in Gallery settings). */
    @Query(
        """SELECT sourceKey, volumeName, mediaId, isVideo, bucketName, displayName, mimeType, sizeBytes,
                  dateTakenMs, dateModifiedSec, status, lastError, sha256
           FROM gallery_queue
           WHERE status = 'REMOVED' AND onPhone = 1
           AND (sha256 IS NULL OR sha256 NOT IN (SELECT t.sha256 FROM gallery_trash t WHERE t.sha256 IS NOT NULL))
           ORDER BY CASE WHEN dateTakenMs > 0 THEN dateTakenMs ELSE dateModifiedSec * 1000 END DESC"""
    )
    fun removedOnPhoneFlow(): Flow<List<GalleryLocalRow>>

    /** "Back up again": every row with these bytes is allowed again (on the phone: queued; gone: stays gone). */
    @Query(
        """UPDATE gallery_queue SET
               status = CASE WHEN status = 'REMOVED_GONE' THEN 'GONE' ELSE 'PENDING' END,
               attempts = 0, nextAttemptAt = 0, lastError = NULL, updatedAt = :now
           WHERE sha256 = :sha AND status IN ('REMOVED', 'REMOVED_GONE')"""
    )
    suspend fun unremoveBySha(sha: String, now: Long): Int

    @Query(
        """UPDATE gallery_queue SET status = 'PENDING', attempts = 0, nextAttemptAt = 0, lastError = NULL, updatedAt = :now
           WHERE sourceKey IN (:keys) AND status = 'REMOVED'"""
    )
    suspend fun unremoveByKeys(keys: List<String>, now: Long): Int

    /** "Stop backing up" for phone items that are not in the cloud (never while one is being sent). */
    @Query(
        """UPDATE gallery_queue SET status = 'REMOVED', updatedAt = :now
           WHERE sourceKey IN (:keys) AND status IN ('PENDING', 'FAILED', 'BLOCKED_ORIGINAL', 'SKIPPED')"""
    )
    suspend fun markRemovedByKeys(keys: List<String>, now: Long): Int

    // ---- trash ---------------------------------------------------------------------------------

    @Upsert
    suspend fun upsertTrash(items: List<GalleryTrashEntity>)

    @Query("SELECT * FROM gallery_trash ORDER BY trashedAt DESC")
    fun trashFlow(): Flow<List<GalleryTrashEntity>>

    @Query("SELECT * FROM gallery_trash")
    suspend fun getTrash(): List<GalleryTrashEntity>

    /** True when a backup with these bytes is in the Gallery trash (never upload it again meanwhile). */
    @Query("SELECT COUNT(*) FROM gallery_trash WHERE sha256 = :sha")
    suspend fun trashCount(sha: String): Int

    @Query("SELECT * FROM gallery_trash WHERE trashedAt <= :before")
    suspend fun getTrashBefore(before: Long): List<GalleryTrashEntity>

    @Query("DELETE FROM gallery_trash WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun deleteTrash(chatId: Long, messageId: Long)

    // ---- cloud index ---------------------------------------------------------------------------

    @Upsert
    suspend fun upsertRemote(items: List<GalleryRemoteEntity>)

    /** Bytes the Gallery backups take in the cloud (every part, every place). */
    @Query("SELECT COALESCE(SUM(partSize), 0) FROM gallery_remote")
    fun cloudBytesFlow(): Flow<Long>

    /** Backed-up files in the cloud (a split file counts once). */
    @Query("SELECT COUNT(*) FROM gallery_remote WHERE partIndex = 0")
    fun cloudItemCountFlow(): Flow<Int>

    @Query("SELECT * FROM gallery_remote WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun getRemote(chatId: Long, messageId: Long): GalleryRemoteEntity?

    @Query("SELECT * FROM gallery_remote WHERE sha256 = :sha ORDER BY partIndex")
    suspend fun findRemoteBySha(sha: String): List<GalleryRemoteEntity>

    @Query("SELECT * FROM gallery_remote WHERE chatId = :chatId AND groupId = :groupId ORDER BY partIndex")
    suspend fun getGroupParts(chatId: Long, groupId: String): List<GalleryRemoteEntity>

    @Query("SELECT messageId FROM gallery_remote WHERE chatId = :chatId")
    suspend fun getRemoteIds(chatId: Long): List<Long>

    @Query("DELETE FROM gallery_remote WHERE chatId = :chatId AND lastSeenRefresh < :refreshId")
    suspend fun deleteRemoteNotSeen(chatId: Long, refreshId: Long): Int

    /** Forgets every indexed item of a chat that no longer exists (a deleted Gallery channel). */
    @Query("DELETE FROM gallery_remote WHERE chatId = :chatId")
    suspend fun deleteRemoteChat(chatId: Long): Int

    /** Items recorded as backed up in [chatId] (used when that chat was deleted). */
    @Query("SELECT * FROM gallery_queue WHERE status = 'DONE' AND remoteChatId = :chatId")
    suspend fun getDoneInChat(chatId: Long): List<GalleryQueueEntity>

    @Query("DELETE FROM gallery_remote WHERE chatId = :chatId AND messageId IN (:messageIds)")
    suspend fun deleteRemote(chatId: Long, messageIds: List<Long>)

    /** Every indexed Gallery message with a content hash (for finding duplicate copies). */
    @Query("SELECT * FROM gallery_remote WHERE sha256 IS NOT NULL")
    suspend fun getAllRemoteWithSha(): List<GalleryRemoteEntity>

    /** Items recorded as backed up with these bytes. */
    @Query("SELECT * FROM gallery_queue WHERE status = 'DONE' AND sha256 = :sha")
    suspend fun getDoneBySha(sha: String): List<GalleryQueueEntity>

    /** The cloud copy was deleted by the user: keep the phone item, never upload it again. */
    @Query("UPDATE gallery_queue SET status = 'REMOVED', remoteChatId = 0, remoteMessageIds = NULL, updatedAt = :now WHERE sha256 = :sha")
    suspend fun markRemovedBySha(sha: String, now: Long)

    // ---- cloud state (trash, deleted for good, favourites kept in Saved Messages) ---------------

    /** Items deleted in TeleNest or no longer backed up, with known bytes (for the cloud state). */
    @Query("SELECT * FROM gallery_queue WHERE status IN ('REMOVED', 'REMOVED_GONE') AND sha256 IS NOT NULL")
    suspend fun getRemovedWithSha(): List<GalleryQueueEntity>

    /** Deleted for good on another phone: never back these bytes up (a file being sent is left alone). */
    @Query(
        """UPDATE gallery_queue SET status = 'REMOVED', remoteChatId = 0, remoteMessageIds = NULL, updatedAt = :now
           WHERE sha256 = :sha AND status NOT IN ('REMOVED', 'REMOVED_GONE', 'UPLOADING')"""
    )
    suspend fun markRemovedByShaIfActive(sha: String, now: Long): Int

    /** "Back up again" / restore made on another phone: rows removed before that time are allowed again. */
    @Query(
        """UPDATE gallery_queue SET
               status = CASE WHEN status = 'REMOVED_GONE' THEN 'GONE' ELSE 'PENDING' END,
               attempts = 0, nextAttemptAt = 0, lastError = NULL, updatedAt = :now
           WHERE sha256 = :sha AND status IN ('REMOVED', 'REMOVED_GONE') AND updatedAt < :before"""
    )
    suspend fun unremoveByShaBefore(sha: String, before: Long, now: Long): Int

    @Query("UPDATE gallery_queue SET sha256 = :sha WHERE sourceKey = :key AND sha256 IS NULL")
    suspend fun setShaIfMissing(key: String, sha: String)

    @Query("DELETE FROM gallery_trash WHERE sha256 = :sha")
    suspend fun deleteTrashBySha(sha: String)

    /*
     * Telegram (TDLib) file ids are only valid while the app runs: after a restart the same number
     * can mean another file. So ids and paths are always written for one message, never "by id".
     */

    /** Fresh ids of one message's file and preview, read from the message in this app run. */
    @Query(
        """UPDATE gallery_remote SET telegramFileId = :fileId, thumbnailFileId = :thumbId,
               thumbnailPath = :thumbPath, localPath = :localPath
           WHERE chatId = :chatId AND messageId = :messageId"""
    )
    suspend fun updateFileIds(chatId: Long, messageId: Long, fileId: Int, thumbId: Int?, thumbPath: String?, localPath: String?)

    @Query("UPDATE gallery_remote SET thumbnailPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun updateThumbnailPath(chatId: Long, messageId: Long, path: String)

    @Query("UPDATE gallery_remote SET localPath = :path WHERE chatId = :chatId AND messageId = :messageId")
    suspend fun updateLocalPath(chatId: Long, messageId: Long, path: String)

    /** 3.9.9: forgets paths that older versions may have stored for the wrong file. */
    @Query("UPDATE gallery_remote SET thumbnailPath = NULL, localPath = NULL")
    suspend fun forgetAllPaths()

    /**
     * Completed Gallery items: single files, and split files only when every part arrived
     * (shown once, as their first part). Items in the Gallery trash are left out. The phone copy
     * ([GalleryGridRow.localKey]) is only used while that file is on the phone.
     */
    @Query(
        """SELECT chatId, messageId, telegramFileId, remoteUniqueId, thumbnailFileId, thumbnailPath, localPath,
                  displayName, mimeType, byteLength, partSize, isVideo, captureSource, captureLocalMs,
                  captureOffsetMin, captureInstantMs, fileModifiedMs, partCount, groupId, sha256, uploadedAt,
                  cameraModel, deviceModel, folderName,
                  (SELECT q.isVideo || '|' || q.mediaId || '|' || q.volumeName FROM gallery_queue q
                   WHERE r.sha256 IS NOT NULL AND q.sha256 = r.sha256
                   AND q.onPhone = 1 AND q.status NOT IN ('GONE', 'REMOVED_GONE')
                   ORDER BY CASE WHEN q.status = 'DONE' THEN 0 ELSE 1 END LIMIT 1) AS localKey
           FROM gallery_remote r
           WHERE partIndex = 0 AND (
               partCount = 1 OR (
                   groupId IS NOT NULL AND
                   (SELECT COUNT(DISTINCT r2.partIndex) FROM gallery_remote r2
                    WHERE r2.chatId = r.chatId AND r2.groupId = r.groupId) = r.partCount
               )
           )
           AND NOT EXISTS (SELECT 1 FROM gallery_trash t
                   WHERE (r.sha256 IS NOT NULL AND t.sha256 = r.sha256 AND t.byteLength = r.byteLength)
                   OR (t.chatId = r.chatId AND t.messageId = r.messageId))"""
    )
    fun galleryGridFlow(): Flow<List<GalleryGridRow>>

    /** The same rows for the items in the Gallery trash (shown in the trash screen). */
    @Query(
        """SELECT chatId, messageId, telegramFileId, remoteUniqueId, thumbnailFileId, thumbnailPath, localPath,
                  displayName, mimeType, byteLength, partSize, isVideo, captureSource, captureLocalMs,
                  captureOffsetMin, captureInstantMs, fileModifiedMs, partCount, groupId, sha256, uploadedAt,
                  cameraModel, deviceModel, folderName,
                  (SELECT q.isVideo || '|' || q.mediaId || '|' || q.volumeName FROM gallery_queue q
                   WHERE r.sha256 IS NOT NULL AND q.sha256 = r.sha256
                   AND q.onPhone = 1 AND q.status NOT IN ('GONE', 'REMOVED_GONE')
                   ORDER BY CASE WHEN q.status = 'DONE' THEN 0 ELSE 1 END LIMIT 1) AS localKey
           FROM gallery_remote r
           WHERE partIndex = 0 AND (
               partCount = 1 OR (
                   groupId IS NOT NULL AND
                   (SELECT COUNT(DISTINCT r2.partIndex) FROM gallery_remote r2
                    WHERE r2.chatId = r.chatId AND r2.groupId = r.groupId) = r.partCount
               )
           )
           AND EXISTS (SELECT 1 FROM gallery_trash t
                   WHERE (r.sha256 IS NOT NULL AND t.sha256 = r.sha256 AND t.byteLength = r.byteLength)
                   OR (t.chatId = r.chatId AND t.messageId = r.messageId))"""
    )
    fun trashedGridFlow(): Flow<List<GalleryGridRow>>

    @Query(
        """SELECT COUNT(*) FROM gallery_remote r
           WHERE chatId = :chatId AND partIndex = 0 AND (
               partCount = 1 OR (
                   groupId IS NOT NULL AND
                   (SELECT COUNT(DISTINCT r2.partIndex) FROM gallery_remote r2
                    WHERE r2.chatId = r.chatId AND r2.groupId = r.groupId) = r.partCount
               )
           )"""
    )
    fun completedCountFlow(chatId: Long): Flow<Int>

    @Transaction
    suspend fun replaceQueueAfterSuccess(item: GalleryQueueEntity, remote: List<GalleryRemoteEntity>) {
        upsertRemote(remote)
        upsertQueue(item)
    }
}
