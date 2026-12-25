package com.awd.teledrive.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface DriveDao {

    data class FileTypeStat(
        val category: String,
        val totalSize: Long,
        val count: Int
    )

    data class TrashStateUpdate(
        val id: Long,
        val parentChatId: Long,
        val isTrashed: Boolean,
        val trashedAt: Long?
    )

    data class StarStateUpdate(
        val id: Long,
        val parentChatId: Long,
        val isStarred: Boolean
    )

    @Query("SELECT * FROM drive_items WHERE isFolder = 1 AND isTrashed = 0 ORDER BY name ASC")
    fun getAllFoldersFlow(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isFolder = 1 ORDER BY name ASC")
    fun getAllFoldersIncludingTrashedFlow(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND isTrashed = 0 ORDER BY createdAt DESC, id DESC")
    fun getAllFiles(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 ORDER BY createdAt DESC, id DESC")
    fun getAllFilesIncludingTrashedFlow(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items")
    suspend fun getAllItemsSync(): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND splitGroupId IN (:groups)")
    suspend fun splitSiblings(groups: List<String>): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isStarred = 1 AND isTrashed = 0 ORDER BY isFolder DESC, createdAt DESC, id DESC")
    fun getStarredItems(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isTrashed = 1 ORDER BY trashedAt DESC, id DESC")
    fun getTrashedItemsFlow(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isTrashed = 1")
    suspend fun getTrashedItemsSync(): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isTrashed = 1 AND trashedAt IS NOT NULL AND trashedAt <= :cutoffTimestamp")
    suspend fun getExpiredTrashedItemsSync(cutoffTimestamp: Long): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isOffline = 1 AND isTrashed = 0 ORDER BY isFolder DESC, createdAt DESC, id DESC")
    fun getOfflineItemsFlow(): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND isTrashed = 0 AND createdAt >= :sinceTimestamp ORDER BY createdAt DESC, id DESC")
    fun getRecentFilesFlow(sinceTimestamp: Long): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE isTrashed = 0 AND name LIKE '%' || :query || '%' ORDER BY isFolder DESC, createdAt DESC, id DESC")
    fun searchGlobal(query: String): Flow<List<DriveItemEntity>>

    @Query("""
        SELECT * FROM drive_items 
        WHERE isTrashed = 0 AND (
            (:virtualParentId != '0' AND virtualParentId = :virtualParentId)
            OR (:virtualParentId = '0' AND parentChatId = :parentChatId AND (virtualParentId IS NULL OR virtualParentId = '0' OR virtualParentId = CAST(:parentChatId AS TEXT)))
        )
        ORDER BY isFolder DESC, createdAt DESC, id DESC
    """)
    fun getItemsFlow(parentChatId: Long, virtualParentId: String): Flow<List<DriveItemEntity>>

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 0 AND virtualParentId = :virtualParentId
        ORDER BY isFolder DESC, createdAt DESC, id DESC
    """)
    fun getItemsInVirtualFolderFlow(virtualParentId: String): Flow<List<DriveItemEntity>>

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 0 AND parentChatId = :parentChatId
          AND (virtualParentId IS NULL OR virtualParentId = '0' OR virtualParentId = CAST(:parentChatId AS TEXT))
        ORDER BY isFolder DESC, createdAt DESC, id DESC
    """)
    fun getItemsInChatRootFlow(parentChatId: Long): Flow<List<DriveItemEntity>>

    @Query("SELECT * FROM drive_items WHERE id = :id AND parentChatId = :parentChatId LIMIT 1")
    suspend fun getItemById(id: Long, parentChatId: Long): DriveItemEntity?

    @Query("SELECT * FROM drive_items WHERE parentChatId = :parentChatId AND id IN (:ids)")
    suspend fun getItemsByIdsInChat(parentChatId: Long, ids: List<Long>): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE virtualId = :virtualId AND isFolder = 1 LIMIT 1")
    suspend fun getVirtualFolderById(virtualId: String): DriveItemEntity?

    @Query("SELECT * FROM drive_items WHERE virtualParentId = :virtualId")
    suspend fun getItemsByVirtualParentSync(virtualId: String): List<DriveItemEntity>

    @Query("SELECT virtualId FROM drive_items WHERE isFolder = 1 AND isVirtual = 1 AND virtualParentId = :virtualParentId AND virtualId IS NOT NULL")
    suspend fun getChildVirtualFolderIdsSync(virtualParentId: String): List<String>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND parentChatId = :chatId AND splitGroupId IS NOT NULL")
    suspend fun getSplitPartRowsInChatSync(chatId: Long): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND isTrashed = 0 AND parentChatId = :chatId AND partIndex = 0")
    suspend fun getActiveHeadFilesByChatSync(chatId: Long): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND isTrashed = 0 AND virtualParentId IN (:virtualParentIds) AND partIndex = 0")
    suspend fun getActiveHeadFilesByVirtualParentsSync(virtualParentIds: List<String>): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isStarred = 1")
    suspend fun getStarredItemsSync(): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE (remoteUniqueId = :uniqueId AND :uniqueId != '') OR (telegramFileId = :fileId AND :fileId != 0) LIMIT 1")
    suspend fun getItemByRemoteUniqueIdOrFileId(uniqueId: String, fileId: Int): DriveItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<DriveItemEntity>)

    @Transaction
    suspend fun insertItemsPreservingStarred(
        items: List<DriveItemEntity>,
        allowUntrash: Boolean = false
    ) {
        if (items.isEmpty()) return
        val existingMap = HashMap<Pair<Long, Long>, DriveItemEntity>(items.size)
        items.groupBy { it.parentChatId }.forEach { (chatId, chatItems) ->
            chatItems.map { it.id }.distinct().chunked(500).forEach { idChunk ->
                getItemsByIdsInChat(chatId, idChunk).forEach { entity ->
                    existingMap[entity.id to entity.parentChatId] = entity
                }
            }
        }
        val merged = items.map { incoming ->
            val existing = existingMap[incoming.id to incoming.parentChatId]
            if (existing != null) {
                // Fail safe toward Trash: never clear isTrashed during message scans unless
                // explicitly permitted after the cloud manifest was verified loaded.
                val finalTrashed = incoming.isTrashed || (!allowUntrash && existing.isTrashed)
                val finalTrashedAt = if (finalTrashed) incoming.trashedAt ?: existing.trashedAt else null
                incoming.copy(
                    // Stars: a star of this phone from before stars were kept in the cloud is kept until it
                    // has been copied there; an unstar from another phone is applied by the repository.
                    isStarred = existing.isStarred || incoming.isStarred,
                    isTrashed = finalTrashed,
                    trashedAt = finalTrashedAt,
                    isOffline = existing.isOffline || incoming.isOffline,
                    offlinePath = existing.offlinePath ?: incoming.offlinePath,
                    localPath = incoming.localPath ?: existing.localPath,
                    thumbnailPath = incoming.thumbnailPath ?: existing.thumbnailPath,
                    virtualParentId = incoming.virtualParentId?.ifEmpty { null } ?: existing.virtualParentId ?: "0"
                )
            } else {
                incoming
            }
        }
        insertItems(merged)
    }

    @Query("UPDATE drive_items SET localPath = :path WHERE remoteUniqueId = :uniqueId")
    suspend fun updateLocalPathByUniqueId(uniqueId: String, path: String?)

    @Query("UPDATE drive_items SET thumbnailPath = :path WHERE thumbnailRemoteUniqueId = :uniqueId OR remoteUniqueId = :uniqueId")
    suspend fun updateThumbnailPathByUniqueId(uniqueId: String, path: String)

    @Query("""
        UPDATE drive_items 
        SET localPath = CASE WHEN remoteUniqueId = :uniqueId THEN :path ELSE localPath END,
            thumbnailPath = CASE WHEN thumbnailRemoteUniqueId = :uniqueId OR remoteUniqueId = :uniqueId THEN :path ELSE thumbnailPath END
        WHERE (remoteUniqueId = :uniqueId AND (localPath IS NULL OR localPath != :path))
           OR (thumbnailRemoteUniqueId = :uniqueId AND (thumbnailPath IS NULL OR thumbnailPath != :path))
    """)
    suspend fun updateFileAndThumbnailPathIfChanged(uniqueId: String, path: String): Int

    @Transaction
    suspend fun updateFileAndThumbnailPathsBatch(updates: Map<String, String>): Int {
        var totalUpdated = 0
        for ((uniqueId, path) in updates) {
            totalUpdated += updateFileAndThumbnailPathIfChanged(uniqueId, path)
        }
        return totalUpdated
    }

    @Query("UPDATE drive_items SET isStarred = :isStarred WHERE id = :id AND parentChatId = :parentChatId")
    suspend fun updateStarred(id: Long, parentChatId: Long, isStarred: Boolean)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE id = :id AND (parentChatId = :parentChatId OR (:parentChatId >= 0 AND parentChatId = 0))")
    suspend fun updateTrashState(id: Long, parentChatId: Long, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE splitGroupId = :splitGroupId AND (parentChatId = :parentChatId OR (:parentChatId >= 0 AND parentChatId = 0))")
    suspend fun updateTrashStateBySplitGroup(splitGroupId: String, parentChatId: Long, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE virtualId = :virtualId")
    suspend fun updateVirtualFolderTrashState(virtualId: String, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE virtualParentId = :virtualParentId")
    suspend fun updateTrashStateByVirtualParent(virtualParentId: String, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE parentChatId = :chatId AND id != :chatId")
    suspend fun updateTrashStateByChat(chatId: Long, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE id IN (:ids) AND (parentChatId = :chatId OR (:chatId >= 0 AND parentChatId = 0))")
    suspend fun updateTrashStateByIdsInChat(chatId: Long, ids: List<Long>, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE splitGroupId IN (:splitGroups) AND (parentChatId = :chatId OR (:chatId >= 0 AND parentChatId = 0))")
    suspend fun updateTrashStateBySplitGroupsInChat(chatId: Long, splitGroups: List<String>, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE virtualId IN (:virtualIds)")
    suspend fun updateVirtualFoldersTrashState(virtualIds: List<String>, isTrashed: Boolean, trashedAt: Long?)

    @Query("UPDATE drive_items SET isTrashed = :isTrashed, trashedAt = :trashedAt WHERE virtualParentId IN (:virtualParentIds)")
    suspend fun updateTrashStateByVirtualParents(virtualParentIds: List<String>, isTrashed: Boolean, trashedAt: Long?)

    @Transaction
    suspend fun batchUpdateTrashState(
        idsByChat: Map<Long, List<Long>>,
        splitGroupsByChat: Map<Long, List<String>>,
        virtualIds: List<String>,
        chatIds: List<Long>,
        isTrashed: Boolean,
        trashedAt: Long?
    ) {
        idsByChat.forEach { (chatId, ids) ->
            ids.distinct().chunked(500).forEach { chunk ->
                updateTrashStateByIdsInChat(chatId, chunk, isTrashed, trashedAt)
            }
        }
        splitGroupsByChat.forEach { (chatId, groups) ->
            groups.distinct().chunked(500).forEach { chunk ->
                updateTrashStateBySplitGroupsInChat(chatId, chunk, isTrashed, trashedAt)
            }
        }
        virtualIds.distinct().chunked(500).forEach { chunk ->
            updateVirtualFoldersTrashState(chunk, isTrashed, trashedAt)
            updateTrashStateByVirtualParents(chunk, isTrashed, trashedAt)
        }
        chatIds.distinct().forEach { chatId ->
            updateTrashStateByChat(chatId, isTrashed, trashedAt)
        }
    }

    @Transaction
    suspend fun batchApplyReconciledStates(
        trashUpdates: List<TrashStateUpdate>,
        starUpdates: List<StarStateUpdate>
    ) {
        trashUpdates.forEach { u ->
            updateTrashState(u.id, u.parentChatId, u.isTrashed, u.trashedAt)
        }
        starUpdates.forEach { u ->
            updateStarred(u.id, u.parentChatId, u.isStarred)
        }
    }

    @Query("UPDATE drive_items SET isOffline = :isOffline, offlinePath = :offlinePath WHERE id = :id AND parentChatId = :parentChatId")
    suspend fun updateOfflineState(id: Long, parentChatId: Long, isOffline: Boolean, offlinePath: String?)

    @Query("UPDATE drive_items SET isOffline = :isOffline WHERE virtualId = :virtualId AND isFolder = 1")
    suspend fun updateVirtualFolderOfflineState(virtualId: String, isOffline: Boolean)

    @Query("UPDATE drive_items SET virtualParentId = :virtualFolderId WHERE id = :messageId")
    suspend fun updateVirtualParent(messageId: Long, virtualFolderId: String)

    @Query("UPDATE drive_items SET virtualParentId = :virtualFolderId WHERE id = :messageId AND parentChatId = :chatId")
    suspend fun updateVirtualParentInChat(messageId: Long, chatId: Long, virtualFolderId: String)

    @Query("UPDATE drive_items SET virtualParentId = :virtualFolderId WHERE parentChatId = :chatId AND id IN (:ids)")
    suspend fun updateVirtualParentByIdsInChat(chatId: Long, ids: List<Long>, virtualFolderId: String)

    @Transaction
    suspend fun batchUpdateVirtualParentInChat(chatId: Long, ids: List<Long>, virtualFolderId: String) {
        ids.distinct().chunked(500).forEach { chunk ->
            updateVirtualParentByIdsInChat(chatId, chunk, virtualFolderId)
        }
    }

    @Query("UPDATE drive_items SET name = :newName WHERE id = :id AND parentChatId = :parentChatId")
    suspend fun renameItem(id: Long, parentChatId: Long, newName: String)

    @Query("UPDATE drive_items SET name = :newName WHERE virtualId = :virtualId AND isFolder = 1")
    suspend fun renameVirtualFolderByVirtualId(virtualId: String, newName: String)

    @Query("DELETE FROM drive_items WHERE id = :id AND parentChatId = :parentChatId")
    suspend fun deleteItemCompletely(id: Long, parentChatId: Long)

    @Query("DELETE FROM drive_items WHERE parentChatId = :chatId AND id IN (:ids)")
    suspend fun deleteItemsByIdsInChat(chatId: Long, ids: List<Long>)

    @Transaction
    suspend fun batchDeleteItems(itemsByChat: Map<Long, List<Long>>) {
        itemsByChat.forEach { (chatId, ids) ->
            ids.distinct().chunked(500).forEach { chunk ->
                deleteItemsByIdsInChat(chatId, chunk)
            }
        }
    }

    @Query("DELETE FROM drive_items WHERE parentChatId = :chatId")
    suspend fun deleteItemsByChat(chatId: Long)

    @Query("SELECT id FROM drive_items WHERE parentChatId = :chatId AND isFolder = 0 AND isTrashed = 0")
    suspend fun getActiveFileIdsByChatSync(chatId: Long): List<Long>

    @Query("DELETE FROM drive_items WHERE parentChatId = :chatId AND isFolder = 0 AND isTrashed = 0 AND id IN (:idsToDelete)")
    suspend fun deleteActiveFilesByIdsInChat(chatId: Long, idsToDelete: List<Long>)

    @Transaction
    suspend fun deleteFilesByChatNotInList(chatId: Long, keepIds: List<Long>) {
        val existingIds = getActiveFileIdsByChatSync(chatId)
        if (existingIds.isEmpty()) return
        val keepSet = keepIds.toHashSet()
        val toDelete = existingIds.filter { it !in keepSet }
        if (toDelete.isEmpty()) return
        toDelete.chunked(500).forEach { chunk ->
            deleteActiveFilesByIdsInChat(chatId, chunk)
        }
    }

    @Query("UPDATE drive_items SET thumbnailPath = NULL")
    suspend fun clearAllThumbnailPaths()

    @Query("UPDATE drive_items SET localPath = NULL WHERE isOffline = 0")
    suspend fun clearAllLocalPaths()

    @Query("UPDATE drive_items SET virtualParentId = '0' WHERE isFolder = 0")
    suspend fun resetAllFileVirtualParents()

    @Query("DELETE FROM drive_items WHERE isFolder = 1 AND isVirtual = 0 AND parentChatId = 0 AND id = 0 AND :savedChatId != 0")
    suspend fun cleanupZeroChatPhysicalFolders(savedChatId: Long)

    @Query("DELETE FROM drive_items WHERE parentChatId = 0 AND :savedChatId != 0")
    suspend fun cleanupAllZeroChatItems(savedChatId: Long)

    @Query("SELECT virtualId FROM drive_items WHERE isFolder = 1 AND isVirtual = 1 AND name LIKE 'Recovered Folder%'")
    suspend fun getRecoveredFolderVirtualIds(): List<String>

    @Query("DELETE FROM drive_items WHERE isFolder = 1 AND isVirtual = 1 AND name LIKE 'Recovered Folder%'")
    suspend fun deleteRecoveredFolders()

    @Transaction
    suspend fun cleanupRecoveredFoldersAndRescueChildren(): List<String> {
        val ids = getRecoveredFolderVirtualIds()
        ids.forEach { vid ->
            updateVirtualParentByOldParent(vid, "0")
        }
        deleteRecoveredFolders()
        return ids
    }

    @Query("UPDATE drive_items SET virtualParentId = :newParentId WHERE virtualParentId = :oldParentId")
    suspend fun updateVirtualParentByOldParent(oldParentId: String, newParentId: String)

    @Query("SELECT * FROM drive_items WHERE isFolder = 1 AND isVirtual = 1")
    suspend fun getAllVirtualFoldersSync(): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 1")
    suspend fun getAllFoldersIncludingTrashedSync(): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND parentChatId = :chatId")
    suspend fun getFilesByChatSync(chatId: Long): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND virtualParentId IN (:virtualParentIds)")
    suspend fun getFilesByVirtualParentsSync(virtualParentIds: List<String>): List<DriveItemEntity>

    @Query("SELECT * FROM drive_items WHERE isFolder = 0 AND splitGroupId IN (:splitGroupIds) AND parentChatId = :chatId")
    suspend fun getSplitPartsByGroupsInChatSync(chatId: Long, splitGroupIds: List<String>): List<DriveItemEntity>

    @Query("UPDATE drive_items SET virtualParentId = :newParentId WHERE virtualId = :virtualId AND isFolder = 1")
    suspend fun updateVirtualFolderParent(virtualId: String, newParentId: String)

    @Query("DELETE FROM drive_items WHERE isFolder = 1 AND isVirtual = 1")
    suspend fun deleteAllVirtualFolders()

    @Transaction
    suspend fun syncVirtualFolders(
        entities: List<DriveItemEntity>,
        allowUntrash: Boolean = false
    ) {
        val existingMap = getAllVirtualFoldersSync().associateBy { it.virtualId }
        deleteAllVirtualFolders()
        val merged = entities.map { incoming ->
            val old = incoming.virtualId?.let { existingMap[it] }
            if (old != null) {
                val finalTrashed = incoming.isTrashed || (!allowUntrash && old.isTrashed)
                val finalTrashedAt = if (finalTrashed) incoming.trashedAt ?: old.trashedAt else null
                incoming.copy(
                    isStarred = old.isStarred || incoming.isStarred,
                    isTrashed = finalTrashed,
                    trashedAt = finalTrashedAt,
                    isOffline = old.isOffline || incoming.isOffline
                )
            } else {
                incoming
            }
        }
        insertItems(merged)
    }

    @Query("""
        SELECT 
            CASE 
                WHEN mimeType LIKE 'image/%' THEN 'Images'
                WHEN mimeType LIKE 'video/%' THEN 'Videos'
                WHEN mimeType LIKE 'audio/%' THEN 'Audio'
                WHEN mimeType LIKE 'application/pdf%' OR mimeType LIKE 'text/%' THEN 'Documents'
                WHEN mimeType LIKE '%android.package-archive%' THEN 'APKs'
                ELSE 'Others'
            END AS category,
            COALESCE(SUM(size), 0) AS totalSize,
            COUNT(*) AS count
        FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0 AND partIndex = 0
        GROUP BY category
    """)
    fun getCloudFileTypeStats(): Flow<List<FileTypeStat>>

    // ---- CursorWindow-safe narrow projections, 1-row revision signals & keyset-paged reads ----

    data class TableRevisionSignal(
        val rowCount: Int,
        val totalSize: Long,
        val trashedCount: Int,
        val starredCount: Int,
        val maxCreatedAt: Long,
        val metaLengthSum: Long
    )

    data class FolderFileAggregateRow(
        val parentChatId: Long,
        val virtualParentId: String?,
        val fileCount: Int,
        val totalSize: Long
    )

    data class CloudCategoryAggregateRow(
        val parentChatId: Long,
        val virtualParentId: String?,
        val category: String,
        val fileCount: Int,
        val totalSize: Long
    )

    data class SplitPartStatRow(
        val id: Long,
        val parentChatId: Long,
        val virtualParentId: String?,
        val splitGroupId: String,
        val partIndex: Int,
        val totalParts: Int,
        val size: Long,
        val isTrashed: Boolean,
        val mimeType: String,
        val nameExt: String
    )

    @Query("""
        SELECT COUNT(*) AS rowCount,
               COALESCE(SUM(size), 0) AS totalSize,
               0 AS trashedCount,
               COALESCE(SUM(CASE WHEN isStarred = 1 THEN 1 ELSE 0 END), 0) AS starredCount,
               COALESCE(MAX(createdAt), 0) AS maxCreatedAt,
               COALESCE(SUM(LENGTH(name) + LENGTH(COALESCE(thumbnailPath, '')) + LENGTH(COALESCE(localPath, '')) + LENGTH(COALESCE(offlinePath, ''))), 0) AS metaLengthSum
        FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0
    """)
    fun observeActiveFilesRevision(): Flow<TableRevisionSignal>

    @Query("""
        SELECT COUNT(*) AS rowCount,
               COALESCE(SUM(size), 0) AS totalSize,
               COUNT(*) AS trashedCount,
               0 AS starredCount,
               COALESCE(MAX(COALESCE(trashedAt, createdAt)), 0) AS maxCreatedAt,
               COALESCE(SUM(LENGTH(name) + LENGTH(COALESCE(thumbnailPath, '')) + LENGTH(COALESCE(localPath, '')) + LENGTH(COALESCE(offlinePath, ''))), 0) AS metaLengthSum
        FROM drive_items
        WHERE isTrashed = 1
    """)
    fun observeTrashedItemsRevision(): Flow<TableRevisionSignal>

    @Query("""
        SELECT COUNT(*) AS rowCount,
               COALESCE(SUM(size), 0) AS totalSize,
               0 AS trashedCount,
               COALESCE(SUM(CASE WHEN isStarred = 1 THEN 1 ELSE 0 END), 0) AS starredCount,
               COALESCE(MAX(createdAt), 0) AS maxCreatedAt,
               COALESCE(SUM(LENGTH(name) + LENGTH(COALESCE(thumbnailPath, '')) + LENGTH(COALESCE(localPath, '')) + LENGTH(COALESCE(offlinePath, ''))), 0) AS metaLengthSum
        FROM drive_items
        WHERE isTrashed = 0 AND virtualParentId = :virtualParentId
    """)
    fun observeVirtualFolderRevision(virtualParentId: String): Flow<TableRevisionSignal>

    @Query("""
        SELECT COUNT(*) AS rowCount,
               COALESCE(SUM(size), 0) AS totalSize,
               0 AS trashedCount,
               COALESCE(SUM(CASE WHEN isStarred = 1 THEN 1 ELSE 0 END), 0) AS starredCount,
               COALESCE(MAX(createdAt), 0) AS maxCreatedAt,
               COALESCE(SUM(LENGTH(name) + LENGTH(COALESCE(thumbnailPath, '')) + LENGTH(COALESCE(localPath, '')) + LENGTH(COALESCE(offlinePath, ''))), 0) AS metaLengthSum
        FROM drive_items
        WHERE isTrashed = 0 AND parentChatId = :parentChatId
          AND (virtualParentId IS NULL OR virtualParentId = '0' OR virtualParentId = CAST(:parentChatId AS TEXT))
    """)
    fun observeChatRootRevision(parentChatId: Long): Flow<TableRevisionSignal>

    @Query("""
        SELECT COUNT(*) AS rowCount,
               COALESCE(SUM(size), 0) AS totalSize,
               0 AS trashedCount,
               COUNT(*) AS starredCount,
               COALESCE(MAX(createdAt), 0) AS maxCreatedAt,
               COALESCE(SUM(LENGTH(name) + LENGTH(COALESCE(thumbnailPath, '')) + LENGTH(COALESCE(localPath, '')) + LENGTH(COALESCE(offlinePath, ''))), 0) AS metaLengthSum
        FROM drive_items
        WHERE isStarred = 1 AND isTrashed = 0
    """)
    fun observeStarredRevision(): Flow<TableRevisionSignal>

    @Query("""
        SELECT parentChatId,
               virtualParentId,
               COUNT(*) AS fileCount,
               COALESCE(SUM(CASE WHEN size > 0 THEN size ELSE 0 END), 0) AS totalSize
        FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0 AND partIndex = 0 AND splitGroupId IS NULL
        GROUP BY parentChatId, virtualParentId
    """)
    suspend fun getActiveNonSplitFolderAggregates(): List<FolderFileAggregateRow>

    @Query("""
        SELECT parentChatId,
               virtualParentId,
               COUNT(*) AS fileCount,
               COALESCE(SUM(CASE WHEN size > 0 THEN size ELSE 0 END), 0) AS totalSize
        FROM drive_items
        WHERE isFolder = 0 AND partIndex = 0 AND splitGroupId IS NULL
        GROUP BY parentChatId, virtualParentId
    """)
    suspend fun getAllNonSplitFolderAggregates(): List<FolderFileAggregateRow>

    @Query("""
        SELECT parentChatId,
               virtualParentId,
               CASE
                   WHEN LOWER(mimeType) LIKE 'image/%' THEN 'Images'
                   WHEN LOWER(SUBSTR(name, -4)) IN ('.jpg', '.png', '.gif', '.bmp', '.svg', '.dng', '.raw', '.ico', '.tif') THEN 'Images'
                   WHEN LOWER(SUBSTR(name, -5)) IN ('.jpeg', '.webp', '.heic', '.heif', '.tiff') THEN 'Images'
                   WHEN LOWER(mimeType) LIKE 'video/%' THEN 'Videos'
                   WHEN LOWER(SUBSTR(name, -4)) IN ('.mp4', '.mkv', '.avi', '.mov', '.flv', '.3gp', '.m4v', '.mpg', '.wmv') THEN 'Videos'
                   WHEN LOWER(SUBSTR(name, -5)) IN ('.webm', '.mpeg') OR LOWER(SUBSTR(name, -3)) = '.ts' THEN 'Videos'
                   WHEN LOWER(mimeType) LIKE 'audio/%' THEN 'Audio'
                   WHEN LOWER(SUBSTR(name, -4)) IN ('.mp3', '.wav', '.aac', '.ogg', '.m4a', '.wma', '.amr') THEN 'Audio'
                   WHEN LOWER(SUBSTR(name, -5)) IN ('.flac', '.opus', '.alac', '.aiff') THEN 'Audio'
                   WHEN LOWER(mimeType) LIKE '%android.package-archive%' THEN 'APKs'
                   WHEN LOWER(SUBSTR(name, -4)) = '.apk' OR LOWER(SUBSTR(name, -5)) IN ('.xapk', '.apks', '.apkm') THEN 'APKs'
                   WHEN LOWER(mimeType) LIKE 'application/pdf%' OR LOWER(mimeType) LIKE 'text/%' THEN 'Documents'
                   WHEN LOWER(mimeType) LIKE '%document%' OR LOWER(mimeType) LIKE '%sheet%' OR LOWER(mimeType) LIKE '%presentation%' THEN 'Documents'
                   WHEN LOWER(mimeType) LIKE '%msword%' OR LOWER(mimeType) LIKE '%excel%' OR LOWER(mimeType) LIKE '%powerpoint%' THEN 'Documents'
                   WHEN LOWER(SUBSTR(name, -4)) IN ('.pdf', '.doc', '.xls', '.ppt', '.txt', '.csv', '.rtf', '.odt', '.ods', '.odp', '.xml') THEN 'Documents'
                   WHEN LOWER(SUBSTR(name, -5)) IN ('.docx', '.xlsx', '.pptx', '.epub', '.json') OR LOWER(SUBSTR(name, -3)) = '.md' THEN 'Documents'
                   ELSE 'Others'
               END AS category,
               COUNT(*) AS fileCount,
               COALESCE(SUM(CASE WHEN size > 0 THEN size ELSE 0 END), 0) AS totalSize
        FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0 AND partIndex = 0 AND splitGroupId IS NULL
        GROUP BY parentChatId, virtualParentId, category
    """)
    suspend fun getActiveNonSplitCloudCategoryAggregates(): List<CloudCategoryAggregateRow>

    @Query("""
        SELECT id, parentChatId, virtualParentId, splitGroupId, partIndex, totalParts, size, isTrashed,
               SUBSTR(mimeType, 1, 128) AS mimeType,
               SUBSTR(name, MAX(1, LENGTH(name) - 16)) AS nameExt
        FROM drive_items
        WHERE isFolder = 0 AND splitGroupId IS NOT NULL
          AND (:includeTrashed = 1 OR isTrashed = 0)
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getSplitPartsPage(
        includeTrashed: Boolean,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<SplitPartStatRow>

    @Query("""
        SELECT * FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getActiveFilesPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity>

    @Query("""
        SELECT id, SUBSTR(name, 1, 512) AS name, size, SUBSTR(mimeType, 1, 128) AS mimeType,
               telegramFileId, parentChatId, isFolder, isStarred,
               NULL AS thumbnailPath, NULL AS localPath, createdAt, thumbnailFileId,
               SUBSTR(COALESCE(remoteUniqueId, ''), 1, 256) AS remoteUniqueId,
               NULL AS thumbnailRemoteUniqueId,
               SUBSTR(splitGroupId, 1, 128) AS splitGroupId,
               partIndex, totalParts, isVirtual,
               SUBSTR(virtualId, 1, 128) AS virtualId,
               SUBSTR(virtualParentId, 1, 128) AS virtualParentId,
               isSecure, isEncrypted, isTrashed, trashedAt, isOffline, NULL AS offlinePath
        FROM drive_items
        WHERE isFolder = 0 AND isTrashed = 0
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT 1
    """)
    suspend fun getActiveFilesSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity?

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 1
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getTrashedItemsPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity>

    @Query("""
        SELECT id, SUBSTR(name, 1, 512) AS name, size, SUBSTR(mimeType, 1, 128) AS mimeType,
               telegramFileId, parentChatId, isFolder, isStarred,
               NULL AS thumbnailPath, NULL AS localPath, createdAt, thumbnailFileId,
               SUBSTR(COALESCE(remoteUniqueId, ''), 1, 256) AS remoteUniqueId,
               NULL AS thumbnailRemoteUniqueId,
               SUBSTR(splitGroupId, 1, 128) AS splitGroupId,
               partIndex, totalParts, isVirtual,
               SUBSTR(virtualId, 1, 128) AS virtualId,
               SUBSTR(virtualParentId, 1, 128) AS virtualParentId,
               isSecure, isEncrypted, isTrashed, trashedAt, isOffline, NULL AS offlinePath
        FROM drive_items
        WHERE isTrashed = 1
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT 1
    """)
    suspend fun getTrashedItemsSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity?

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 1 AND trashedAt IS NOT NULL AND trashedAt <= :cutoffTimestamp
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getExpiredTrashedItemsPage(
        cutoffTimestamp: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity>

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 0 AND virtualParentId = :virtualParentId
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getItemsInVirtualFolderPage(
        virtualParentId: String,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity>

    @Query("""
        SELECT id, SUBSTR(name, 1, 512) AS name, size, SUBSTR(mimeType, 1, 128) AS mimeType,
               telegramFileId, parentChatId, isFolder, isStarred,
               NULL AS thumbnailPath, NULL AS localPath, createdAt, thumbnailFileId,
               SUBSTR(COALESCE(remoteUniqueId, ''), 1, 256) AS remoteUniqueId,
               NULL AS thumbnailRemoteUniqueId,
               SUBSTR(splitGroupId, 1, 128) AS splitGroupId,
               partIndex, totalParts, isVirtual,
               SUBSTR(virtualId, 1, 128) AS virtualId,
               SUBSTR(virtualParentId, 1, 128) AS virtualParentId,
               isSecure, isEncrypted, isTrashed, trashedAt, isOffline, NULL AS offlinePath
        FROM drive_items
        WHERE isTrashed = 0 AND virtualParentId = :virtualParentId
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT 1
    """)
    suspend fun getItemsInVirtualFolderSafeSingleRow(
        virtualParentId: String,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long
    ): DriveItemEntity?

    @Query("""
        SELECT * FROM drive_items
        WHERE isTrashed = 0 AND parentChatId = :parentChatId
          AND (virtualParentId IS NULL OR virtualParentId = '0' OR virtualParentId = CAST(:parentChatId AS TEXT))
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getItemsInChatRootPage(
        parentChatId: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity>

    @Query("""
        SELECT id, SUBSTR(name, 1, 512) AS name, size, SUBSTR(mimeType, 1, 128) AS mimeType,
               telegramFileId, parentChatId, isFolder, isStarred,
               NULL AS thumbnailPath, NULL AS localPath, createdAt, thumbnailFileId,
               SUBSTR(COALESCE(remoteUniqueId, ''), 1, 256) AS remoteUniqueId,
               NULL AS thumbnailRemoteUniqueId,
               SUBSTR(splitGroupId, 1, 128) AS splitGroupId,
               partIndex, totalParts, isVirtual,
               SUBSTR(virtualId, 1, 128) AS virtualId,
               SUBSTR(virtualParentId, 1, 128) AS virtualParentId,
               isSecure, isEncrypted, isTrashed, trashedAt, isOffline, NULL AS offlinePath
        FROM drive_items
        WHERE isTrashed = 0 AND parentChatId = :parentChatId
          AND (virtualParentId IS NULL OR virtualParentId = '0' OR virtualParentId = CAST(:parentChatId AS TEXT))
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT 1
    """)
    suspend fun getItemsInChatRootSafeSingleRow(
        parentChatId: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long
    ): DriveItemEntity?

    @Query("""
        SELECT * FROM drive_items
        WHERE isStarred = 1 AND isTrashed = 0
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT :limit
    """)
    suspend fun getStarredItemsPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity>

    @Query("""
        SELECT id, SUBSTR(name, 1, 512) AS name, size, SUBSTR(mimeType, 1, 128) AS mimeType,
               telegramFileId, parentChatId, isFolder, isStarred,
               NULL AS thumbnailPath, NULL AS localPath, createdAt, thumbnailFileId,
               SUBSTR(COALESCE(remoteUniqueId, ''), 1, 256) AS remoteUniqueId,
               NULL AS thumbnailRemoteUniqueId,
               SUBSTR(splitGroupId, 1, 128) AS splitGroupId,
               partIndex, totalParts, isVirtual,
               SUBSTR(virtualId, 1, 128) AS virtualId,
               SUBSTR(virtualParentId, 1, 128) AS virtualParentId,
               isSecure, isEncrypted, isTrashed, trashedAt, isOffline, NULL AS offlinePath
        FROM drive_items
        WHERE isStarred = 1 AND isTrashed = 0
          AND (:hasCursor = 0 OR id > :lastId OR (id = :lastId AND parentChatId > :lastChatId))
        ORDER BY id ASC, parentChatId ASC
        LIMIT 1
    """)
    suspend fun getStarredItemsSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity?
}
