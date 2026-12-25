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
}
