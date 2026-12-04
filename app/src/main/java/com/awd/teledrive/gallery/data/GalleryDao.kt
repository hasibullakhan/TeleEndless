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

    @Query("DELETE FROM gallery_remote WHERE chatId != :chatId")
    suspend fun deleteRemoteOtherChats(chatId: Long): Int

    @Query("DELETE FROM gallery_remote WHERE chatId = :chatId AND messageId IN (:messageIds)")
    suspend fun deleteRemote(chatId: Long, messageIds: List<Long>)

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
                  captureOffsetMin, captureInstantMs, fileModifiedMs, partCount, groupId, sha256, uploadedAt
           FROM gallery_remote r
           WHERE chatId = :chatId AND partIndex = 0 AND (
               partCount = 1 OR (
                   groupId IS NOT NULL AND
                   (SELECT COUNT(DISTINCT r2.partIndex) FROM gallery_remote r2
                    WHERE r2.chatId = r.chatId AND r2.groupId = r.groupId) = r.partCount
               )
           )"""
    )
    fun galleryGridFlow(chatId: Long): Flow<List<GalleryGridRow>>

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
