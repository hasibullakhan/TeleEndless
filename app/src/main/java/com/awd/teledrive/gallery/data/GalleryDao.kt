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
           AND bucketKey IN (:buckets)
           ORDER BY CASE WHEN dateTakenMs > 0 THEN dateTakenMs ELSE dateModifiedSec * 1000 END DESC
           LIMIT :limit"""
    )
    suspend fun nextBatchSelected(buckets: List<String>, now: Long, maxAttempts: Int, limit: Int): List<GalleryQueueEntity>

    @Query(
        """SELECT * FROM gallery_queue
           WHERE (status = 'PENDING' OR (status = 'FAILED' AND attempts < :maxAttempts AND nextAttemptAt <= :now))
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

    /** Phone items of the chosen folders that are not in the cloud yet (for the Gallery grid). */
    @Query(
        """SELECT sourceKey, volumeName, mediaId, isVideo, bucketName, displayName, mimeType, sizeBytes,
                  dateTakenMs, dateModifiedSec, status, lastError
           FROM gallery_queue
           WHERE status IN ('PENDING', 'UPLOADING', 'FAILED', 'BLOCKED_ORIGINAL', 'SKIPPED', 'REMOVED')
           AND bucketKey IN (:buckets)"""
    )
    fun localNotBackedUpSelectedFlow(buckets: List<String>): Flow<List<GalleryLocalRow>>

    @Query(
        """SELECT sourceKey, volumeName, mediaId, isVideo, bucketName, displayName, mimeType, sizeBytes,
                  dateTakenMs, dateModifiedSec, status, lastError
           FROM gallery_queue
           WHERE status IN ('PENDING', 'UPLOADING', 'FAILED', 'BLOCKED_ORIGINAL', 'SKIPPED', 'REMOVED')"""
    )
    fun localNotBackedUpAllFlow(): Flow<List<GalleryLocalRow>>

    /** Bytes still to upload (pending + uploading + retryable failures), for the time estimate. */
    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM gallery_queue WHERE status IN ('PENDING', 'UPLOADING', 'FAILED')")
    suspend fun remainingBytesAll(): Long

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM gallery_queue WHERE status IN ('PENDING', 'UPLOADING', 'FAILED') AND bucketKey IN (:buckets)")
    suspend fun remainingBytesSelected(buckets: List<String>): Long

    @Query("SELECT MAX(uploadedAt) FROM gallery_queue WHERE status = 'DONE'")
    fun lastBackupAtFlow(): Flow<Long?>

    @Query("SELECT status, COUNT(*) AS count FROM gallery_queue WHERE bucketKey IN (:buckets) GROUP BY status")
    fun statusCountsSelectedFlow(buckets: List<String>): Flow<List<GalleryStatusCount>>

    @Query("SELECT status, COUNT(*) AS count FROM gallery_queue GROUP BY status")
    fun statusCountsAllFlow(): Flow<List<GalleryStatusCount>>

    @Query("SELECT lastError FROM gallery_queue WHERE status = 'FAILED' AND lastError IS NOT NULL ORDER BY updatedAt DESC LIMIT 1")
    fun lastErrorFlow(): Flow<String?>

    @Query("SELECT COUNT(*) FROM gallery_queue")
    suspend fun queueSize(): Int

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

    /** The cloud copy was deleted by the user: keep the phone item, never upload it again. */
    @Query("UPDATE gallery_queue SET status = 'REMOVED', remoteChatId = 0, remoteMessageIds = NULL, updatedAt = :now WHERE sha256 = :sha")
    suspend fun markRemovedBySha(sha: String, now: Long)

    @Query("UPDATE gallery_remote SET thumbnailPath = :path WHERE thumbnailFileId = :fileId")
    suspend fun updateThumbnailPath(fileId: Int, path: String)

    @Query("UPDATE gallery_remote SET localPath = :path WHERE telegramFileId = :fileId")
    suspend fun updateLocalPath(fileId: Int, path: String)

    /**
     * Completed Gallery items: single files, and split files only when every part arrived
     * (shown once, as their first part).
     */
    @Query(
        """SELECT chatId, messageId, telegramFileId, remoteUniqueId, thumbnailFileId, thumbnailPath, localPath,
                  displayName, mimeType, byteLength, partSize, isVideo, captureSource, captureLocalMs,
                  captureOffsetMin, captureInstantMs, fileModifiedMs, partCount, groupId, sha256, uploadedAt,
                  cameraModel, deviceModel, folderName,
                  (SELECT q.isVideo || '|' || q.mediaId || '|' || q.volumeName FROM gallery_queue q
                   WHERE r.sha256 IS NOT NULL AND q.sha256 = r.sha256
                   ORDER BY CASE WHEN q.status = 'DONE' THEN 0 ELSE 1 END LIMIT 1) AS localKey
           FROM gallery_remote r
           WHERE partIndex = 0 AND (
               partCount = 1 OR (
                   groupId IS NOT NULL AND
                   (SELECT COUNT(DISTINCT r2.partIndex) FROM gallery_remote r2
                    WHERE r2.chatId = r.chatId AND r2.groupId = r.groupId) = r.partCount
               )
           )"""
    )
    fun galleryGridFlow(): Flow<List<GalleryGridRow>>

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
