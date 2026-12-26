package com.awd.teledrive.di

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.data.local.TeleDriveDatabase
import com.awd.teledrive.data.local.TransferDao
import com.awd.teledrive.data.local.TransferEntity
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reference-counted handle around a slot's [TeleDriveDatabase] so `deleteAccountDatabase`
 * never closes a database connection pool while an in-flight DAO call is executing (F-02).
 */
internal class TrackedSlotDatabase(
    val slot: String,
    val db: TeleDriveDatabase,
    private val onLastReleaseClose: (() -> Unit)? = null
) {
    private val activeOps = AtomicInteger(0)
    private val closing = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun tryAcquire(): Boolean {
        while (true) {
            if (closing.get()) return false
            val cur = activeOps.get()
            if (cur < 0) return false
            if (activeOps.compareAndSet(cur, cur + 1)) {
                if (closing.get()) {
                    release()
                    return false
                }
                return true
            }
        }
    }

    fun release() {
        val remaining = activeOps.decrementAndGet()
        if (remaining <= 0 && closing.get()) {
            closeOnce()
        }
    }

    fun markForClose() {
        closing.set(true)
        if (activeOps.get() <= 0) {
            closeOnce()
        }
    }

    private fun closeOnce() {
        if (closed.compareAndSet(false, true)) {
            runCatching { db.close() }
            runCatching { onLastReleaseClose?.invoke() }
        }
    }
}

@Singleton
class AccountDatabaseManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val databases = ConcurrentHashMap<String, TrackedSlotDatabase>()
    private val galleryDatabases = ConcurrentHashMap<String, com.awd.teledrive.gallery.data.GalleryDatabase>()
    private val driveDbResetSlots = ConcurrentHashMap.newKeySet<String>()
    private val prefs = context.getSharedPreferences("teledrive_accounts_store", Context.MODE_PRIVATE)

    private val _activeSlotId = MutableStateFlow(
        prefs.getString("active_account_slot", "default")?.takeIf { it.isNotBlank() } ?: "default"
    )
    val activeSlotId: StateFlow<String> = _activeSlotId.asStateFlow()

    // Atomic snapshot of the currently active slot+database handle (F-02).
    private val activeHandleRef = AtomicReference<TrackedSlotDatabase?>(null)

    /** Returns true once after a slot's Drive database had to be backed up and recreated. */
    fun consumeNeedsFreshDriveSync(slotId: String = _activeSlotId.value): Boolean =
        driveDbResetSlots.remove(slotId.ifBlank { "default" })

    private fun getDatabaseName(slotId: String): String {
        val clean = slotId.ifBlank { "default" }
        return if (clean == "default") "teledrive.db" else "teledrive_$clean.db"
    }

    @Synchronized
    internal fun getTrackedDatabase(slotId: String = _activeSlotId.value): TrackedSlotDatabase {
        val clean = slotId.ifBlank { "default" }
        databases[clean]?.let { return it }
        val dbName = getDatabaseName(clean)
        val dbFile = context.getDatabasePath(dbName)
        if (com.awd.teledrive.data.local.DatabaseBackupHelper.prepareBeforeOpen(
                dbFile,
                TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS
            )
        ) {
            android.util.Log.w(
                "AccountDatabaseManager",
                "Backed up incompatible/corrupt Drive DB '$dbName' to '${dbName}.bak' and recreating clean DB"
            )
            driveDbResetSlots.add(clean)
        }
        val built = Room.databaseBuilder(
            context,
            TeleDriveDatabase::class.java,
            dbName
        )
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(
                TeleDriveDatabase.MIGRATION_5_6,
                TeleDriveDatabase.MIGRATION_6_7,
                TeleDriveDatabase.MIGRATION_7_8
            )
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                    android.util.Log.w(
                        "AccountDatabaseManager",
                        "Drive DB '$dbName' underwent destructive migration; scheduling fresh Drive sync"
                    )
                    driveDbResetSlots.add(clean)
                }
            })
            .fallbackToDestructiveMigrationOnDowngrade(true)
            .build()
        val tracked = TrackedSlotDatabase(clean, built)
        databases[clean] = tracked
        if (clean == _activeSlotId.value.ifBlank { "default" }) {
            activeHandleRef.set(tracked)
        }
        return tracked
    }

    fun getDatabase(slotId: String = _activeSlotId.value): TeleDriveDatabase =
        getTrackedDatabase(slotId).db

    /**
     * Atomically acquires a lease on the currently active slot's database handle so a concurrent
     * slot switch or account deletion cannot split or close the DB mid-operation (F-02).
     */
    internal inline fun <T> withActiveDatabase(block: (TeleDriveDatabase) -> T): T {
        repeat(3) {
            val slot = _activeSlotId.value.ifBlank { "default" }
            val cached = activeHandleRef.get()
            val handle = if (cached != null && cached.slot == slot) cached else getTrackedDatabase(slot)
            if (handle.tryAcquire()) {
                return try {
                    block(handle.db)
                } finally {
                    handle.release()
                }
            }
        }
        val fallback = getTrackedDatabase(_activeSlotId.value)
        return block(fallback.db)
    }

    private fun getGalleryDatabaseName(slotId: String): String {
        val clean = slotId.ifBlank { "default" }
        return if (clean == "default") "teledrive_gallery.db" else "teledrive_gallery_$clean.db"
    }

    /**
     * Kept in no_backup: an Android backup restored on another phone (or after a reinstall) would
     * carry queue rows keyed by the old phone's media IDs. The queue is rebuilt from the phone and
     * the cloud index from the Gallery channel instead.
     */
    private fun getGalleryDatabaseFile(slotId: String): java.io.File =
        java.io.File(context.noBackupFilesDir, getGalleryDatabaseName(slotId))

    /** Gallery Backup's own database for one account (queue + cloud index), separate from Drive. */
    @Synchronized
    fun getGalleryDatabase(slotId: String = _activeSlotId.value): com.awd.teledrive.gallery.data.GalleryDatabase {
        val clean = slotId.ifBlank { "default" }
        galleryDatabases[clean]?.let { return it }
        val dbFile = getGalleryDatabaseFile(clean)
        if (com.awd.teledrive.data.local.DatabaseBackupHelper.prepareBeforeOpen(
                dbFile,
                com.awd.teledrive.gallery.data.GalleryDatabase.SUPPORTED_MIGRATION_VERSIONS
            )
        ) {
            android.util.Log.w(
                "AccountDatabaseManager",
                "Backed up incompatible/corrupt Gallery DB '${dbFile.name}' to '${dbFile.name}.bak'; resetting cloud index bookkeeping"
            )
            com.awd.teledrive.gallery.GallerySettingsStore.resetIndexBookkeeping(context, clean)
        }
        val built = Room.databaseBuilder(
            context,
            com.awd.teledrive.gallery.data.GalleryDatabase::class.java,
            dbFile.absolutePath
        )
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(
                com.awd.teledrive.gallery.data.GalleryDatabase.MIGRATION_1_2,
                com.awd.teledrive.gallery.data.GalleryDatabase.MIGRATION_2_3
            )
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                    android.util.Log.w(
                        "AccountDatabaseManager",
                        "Gallery DB '${dbFile.name}' underwent destructive migration; resetting cloud index bookkeeping"
                    )
                    com.awd.teledrive.gallery.GallerySettingsStore.resetIndexBookkeeping(context, clean)
                }
            })
            .fallbackToDestructiveMigrationOnDowngrade(true)
            .build()
        galleryDatabases[clean] = built
        return built
    }

    @Synchronized
    fun switchAccountSlot(slotId: String) {
        val clean = slotId.ifBlank { "default" }
        val handle = getTrackedDatabase(clean)
        activeHandleRef.set(handle)
        _activeSlotId.value = clean
    }

    @Synchronized
    fun deleteAccountDatabase(slotId: String) {
        val clean = slotId.ifBlank { "default" }
        val dbName = getDatabaseName(clean)
        val existing = databases.remove(clean)
        if (activeHandleRef.get()?.slot == clean) {
            activeHandleRef.set(null)
        }
        if (existing != null) {
            // Defer close until in-flight operations finish; delete file immediately once closed.
            existing.markForClose()
            runCatching { context.deleteDatabase(dbName) }
        } else {
            runCatching { context.deleteDatabase(dbName) }
        }
        // Gallery Backup's local data for this account (the cloud copies stay in Telegram).
        try {
            galleryDatabases.remove(clean)?.close()
        } catch (_: Exception) {}
        try {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(getGalleryDatabaseFile(clean))
        } catch (_: Exception) {}
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class SwitchableDriveDao(
    private val manager: AccountDatabaseManager
) : DriveDao {

    private fun daoFor(slotId: String): DriveDao =
        manager.getDatabase(slotId).driveDao()

    private inline fun <T> withDao(block: (DriveDao) -> T): T =
        manager.withActiveDatabase { db -> block(db.driveDao()) }

    override fun getAllFoldersFlow(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getAllFoldersFlow() }

    override fun getAllFoldersIncludingTrashedFlow(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getAllFoldersIncludingTrashedFlow() }

    override fun getAllFiles(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getAllFiles() }

    override fun getAllFilesIncludingTrashedFlow(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getAllFilesIncludingTrashedFlow() }

    override suspend fun getAllItemsSync(): List<DriveItemEntity> =
        withDao { it.getAllItemsSync() }

    override suspend fun getAllFoldersIncludingTrashedSync(): List<DriveItemEntity> =
        withDao { it.getAllFoldersIncludingTrashedSync() }

    override suspend fun getFilesByChatSync(chatId: Long): List<DriveItemEntity> =
        withDao { it.getFilesByChatSync(chatId) }

    override suspend fun getFilesByVirtualParentsSync(virtualParentIds: List<String>): List<DriveItemEntity> =
        withDao { it.getFilesByVirtualParentsSync(virtualParentIds) }

    override suspend fun getSplitPartsByGroupsInChatSync(chatId: Long, splitGroupIds: List<String>): List<DriveItemEntity> =
        withDao { it.getSplitPartsByGroupsInChatSync(chatId, splitGroupIds) }

    override suspend fun updateVirtualFolderParent(virtualId: String, newParentId: String) =
        withDao { it.updateVirtualFolderParent(virtualId, newParentId) }

    override suspend fun splitSiblings(groups: List<String>): List<DriveItemEntity> =
        withDao { it.splitSiblings(groups) }

    override fun getStarredItems(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getStarredItems() }

    override fun getTrashedItemsFlow(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getTrashedItemsFlow() }

    override suspend fun getTrashedItemsSync(): List<DriveItemEntity> =
        withDao { it.getTrashedItemsSync() }

    override suspend fun getExpiredTrashedItemsSync(cutoffTimestamp: Long): List<DriveItemEntity> =
        withDao { it.getExpiredTrashedItemsSync(cutoffTimestamp) }

    override fun getOfflineItemsFlow(): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getOfflineItemsFlow() }

    override fun getRecentFilesFlow(sinceTimestamp: Long): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getRecentFilesFlow(sinceTimestamp) }

    override fun searchGlobal(query: String): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).searchGlobal(query) }

    override fun getItemsFlow(parentChatId: Long, virtualParentId: String): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getItemsFlow(parentChatId, virtualParentId) }

    override fun getItemsInVirtualFolderFlow(virtualParentId: String): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getItemsInVirtualFolderFlow(virtualParentId) }

    override fun getItemsInChatRootFlow(parentChatId: Long): Flow<List<DriveItemEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getItemsInChatRootFlow(parentChatId) }

    override suspend fun getItemById(id: Long, parentChatId: Long): DriveItemEntity? =
        withDao { it.getItemById(id, parentChatId) }

    override suspend fun getItemsByIdsInChat(parentChatId: Long, ids: List<Long>): List<DriveItemEntity> =
        withDao { it.getItemsByIdsInChat(parentChatId, ids) }

    override suspend fun getVirtualFolderById(virtualId: String): DriveItemEntity? =
        withDao { it.getVirtualFolderById(virtualId) }

    override suspend fun getItemsByVirtualParentSync(virtualId: String): List<DriveItemEntity> =
        withDao { it.getItemsByVirtualParentSync(virtualId) }

    override suspend fun getChildVirtualFolderIdsSync(virtualParentId: String): List<String> =
        withDao { it.getChildVirtualFolderIdsSync(virtualParentId) }

    override suspend fun getSplitPartRowsInChatSync(chatId: Long): List<DriveItemEntity> =
        withDao { it.getSplitPartRowsInChatSync(chatId) }

    override suspend fun getActiveHeadFilesByChatSync(chatId: Long): List<DriveItemEntity> =
        withDao { it.getActiveHeadFilesByChatSync(chatId) }

    override suspend fun getActiveHeadFilesByVirtualParentsSync(virtualParentIds: List<String>): List<DriveItemEntity> =
        withDao { it.getActiveHeadFilesByVirtualParentsSync(virtualParentIds) }

    override suspend fun getStarredItemsSync(): List<DriveItemEntity> =
        withDao { it.getStarredItemsSync() }

    override suspend fun getItemByRemoteUniqueIdOrFileId(uniqueId: String, fileId: Int): DriveItemEntity? =
        withDao { it.getItemByRemoteUniqueIdOrFileId(uniqueId, fileId) }

    override suspend fun insertItems(items: List<DriveItemEntity>) =
        withDao { it.insertItems(items) }

    override suspend fun insertItemsPreservingStarred(items: List<DriveItemEntity>, allowUntrash: Boolean) =
        withDao { it.insertItemsPreservingStarred(items, allowUntrash) }

    override suspend fun updateLocalPathByUniqueId(uniqueId: String, path: String?) =
        withDao { it.updateLocalPathByUniqueId(uniqueId, path) }

    override suspend fun updateThumbnailPathByUniqueId(uniqueId: String, path: String) =
        withDao { it.updateThumbnailPathByUniqueId(uniqueId, path) }

    override suspend fun updateFileAndThumbnailPathIfChanged(uniqueId: String, path: String): Int =
        withDao { it.updateFileAndThumbnailPathIfChanged(uniqueId, path) }

    override suspend fun updateFileAndThumbnailPathsBatch(updates: Map<String, String>): Int =
        withDao { it.updateFileAndThumbnailPathsBatch(updates) }

    override suspend fun updateStarred(id: Long, parentChatId: Long, isStarred: Boolean) =
        withDao { it.updateStarred(id, parentChatId, isStarred) }

    override suspend fun updateTrashState(id: Long, parentChatId: Long, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashState(id, parentChatId, isTrashed, trashedAt) }

    override suspend fun updateTrashStateBySplitGroup(splitGroupId: String, parentChatId: Long, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateBySplitGroup(splitGroupId, parentChatId, isTrashed, trashedAt) }

    override suspend fun updateVirtualFolderTrashState(virtualId: String, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateVirtualFolderTrashState(virtualId, isTrashed, trashedAt) }

    override suspend fun updateTrashStateByVirtualParent(virtualParentId: String, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateByVirtualParent(virtualParentId, isTrashed, trashedAt) }

    override suspend fun updateTrashStateByChat(chatId: Long, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateByChat(chatId, isTrashed, trashedAt) }

    override suspend fun updateTrashStateByIdsInChat(chatId: Long, ids: List<Long>, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateByIdsInChat(chatId, ids, isTrashed, trashedAt) }

    override suspend fun updateTrashStateBySplitGroupsInChat(chatId: Long, splitGroups: List<String>, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateBySplitGroupsInChat(chatId, splitGroups, isTrashed, trashedAt) }

    override suspend fun updateVirtualFoldersTrashState(virtualIds: List<String>, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateVirtualFoldersTrashState(virtualIds, isTrashed, trashedAt) }

    override suspend fun updateTrashStateByVirtualParents(virtualParentIds: List<String>, isTrashed: Boolean, trashedAt: Long?) =
        withDao { it.updateTrashStateByVirtualParents(virtualParentIds, isTrashed, trashedAt) }

    override suspend fun batchUpdateTrashState(
        idsByChat: Map<Long, List<Long>>,
        splitGroupsByChat: Map<Long, List<String>>,
        virtualIds: List<String>,
        chatIds: List<Long>,
        isTrashed: Boolean,
        trashedAt: Long?
    ) = withDao { it.batchUpdateTrashState(idsByChat, splitGroupsByChat, virtualIds, chatIds, isTrashed, trashedAt) }

    override suspend fun batchApplyReconciledStates(
        trashUpdates: List<DriveDao.TrashStateUpdate>,
        starUpdates: List<DriveDao.StarStateUpdate>
    ) = withDao { it.batchApplyReconciledStates(trashUpdates, starUpdates) }

    override suspend fun updateOfflineState(id: Long, parentChatId: Long, isOffline: Boolean, offlinePath: String?) =
        withDao { it.updateOfflineState(id, parentChatId, isOffline, offlinePath) }

    override suspend fun updateVirtualFolderOfflineState(virtualId: String, isOffline: Boolean) =
        withDao { it.updateVirtualFolderOfflineState(virtualId, isOffline) }

    override suspend fun updateVirtualParent(messageId: Long, virtualFolderId: String) =
        withDao { it.updateVirtualParent(messageId, virtualFolderId) }

    override suspend fun updateVirtualParentInChat(messageId: Long, chatId: Long, virtualFolderId: String) =
        withDao { it.updateVirtualParentInChat(messageId, chatId, virtualFolderId) }

    override suspend fun updateVirtualParentByIdsInChat(chatId: Long, ids: List<Long>, virtualFolderId: String) =
        withDao { it.updateVirtualParentByIdsInChat(chatId, ids, virtualFolderId) }

    override suspend fun batchUpdateVirtualParentInChat(chatId: Long, ids: List<Long>, virtualFolderId: String) =
        withDao { it.batchUpdateVirtualParentInChat(chatId, ids, virtualFolderId) }

    override suspend fun renameItem(id: Long, parentChatId: Long, newName: String) =
        withDao { it.renameItem(id, parentChatId, newName) }

    override suspend fun renameVirtualFolderByVirtualId(virtualId: String, newName: String) =
        withDao { it.renameVirtualFolderByVirtualId(virtualId, newName) }

    override suspend fun deleteItemCompletely(id: Long, parentChatId: Long) =
        withDao { it.deleteItemCompletely(id, parentChatId) }

    override suspend fun deleteItemsByIdsInChat(chatId: Long, ids: List<Long>) =
        withDao { it.deleteItemsByIdsInChat(chatId, ids) }

    override suspend fun batchDeleteItems(itemsByChat: Map<Long, List<Long>>) =
        withDao { it.batchDeleteItems(itemsByChat) }

    override suspend fun deleteItemsByChat(chatId: Long) =
        withDao { it.deleteItemsByChat(chatId) }

    override suspend fun getActiveFileIdsByChatSync(chatId: Long): List<Long> =
        withDao { it.getActiveFileIdsByChatSync(chatId) }

    override suspend fun deleteActiveFilesByIdsInChat(chatId: Long, idsToDelete: List<Long>) =
        withDao { it.deleteActiveFilesByIdsInChat(chatId, idsToDelete) }

    override suspend fun deleteFilesByChatNotInList(chatId: Long, keepIds: List<Long>) =
        withDao { it.deleteFilesByChatNotInList(chatId, keepIds) }

    override suspend fun clearAllThumbnailPaths() =
        withDao { it.clearAllThumbnailPaths() }

    override suspend fun clearAllLocalPaths() =
        withDao { it.clearAllLocalPaths() }

    override suspend fun resetAllFileVirtualParents() =
        withDao { it.resetAllFileVirtualParents() }

    override suspend fun cleanupZeroChatPhysicalFolders(savedChatId: Long) =
        withDao { it.cleanupZeroChatPhysicalFolders(savedChatId) }

    override suspend fun cleanupAllZeroChatItems(savedChatId: Long) =
        withDao { it.cleanupAllZeroChatItems(savedChatId) }

    override suspend fun getRecoveredFolderVirtualIds(): List<String> =
        withDao { it.getRecoveredFolderVirtualIds() }

    override suspend fun deleteRecoveredFolders() =
        withDao { it.deleteRecoveredFolders() }

    override suspend fun cleanupRecoveredFoldersAndRescueChildren(): List<String> =
        withDao { it.cleanupRecoveredFoldersAndRescueChildren() }

    override suspend fun updateVirtualParentByOldParent(oldParentId: String, newParentId: String) =
        withDao { it.updateVirtualParentByOldParent(oldParentId, newParentId) }

    override suspend fun getAllVirtualFoldersSync(): List<DriveItemEntity> =
        withDao { it.getAllVirtualFoldersSync() }

    override suspend fun deleteAllVirtualFolders() =
        withDao { it.deleteAllVirtualFolders() }

    override suspend fun syncVirtualFolders(entities: List<DriveItemEntity>, allowUntrash: Boolean) =
        withDao { it.syncVirtualFolders(entities, allowUntrash) }

    override fun getCloudFileTypeStats(): Flow<List<DriveDao.FileTypeStat>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getCloudFileTypeStats() }

    override fun observeActiveFilesRevision(): Flow<DriveDao.TableRevisionSignal> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).observeActiveFilesRevision() }

    override fun observeTrashedItemsRevision(): Flow<DriveDao.TableRevisionSignal> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).observeTrashedItemsRevision() }

    override fun observeVirtualFolderRevision(virtualParentId: String): Flow<DriveDao.TableRevisionSignal> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).observeVirtualFolderRevision(virtualParentId) }

    override fun observeChatRootRevision(parentChatId: Long): Flow<DriveDao.TableRevisionSignal> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).observeChatRootRevision(parentChatId) }

    override fun observeStarredRevision(): Flow<DriveDao.TableRevisionSignal> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).observeStarredRevision() }

    override suspend fun getActiveNonSplitFolderAggregates(): List<DriveDao.FolderFileAggregateRow> =
        withDao { it.getActiveNonSplitFolderAggregates() }

    override suspend fun getAllNonSplitFolderAggregates(): List<DriveDao.FolderFileAggregateRow> =
        withDao { it.getAllNonSplitFolderAggregates() }

    override suspend fun getActiveNonSplitCloudCategoryAggregates(): List<DriveDao.CloudCategoryAggregateRow> =
        withDao { it.getActiveNonSplitCloudCategoryAggregates() }

    override suspend fun getSplitPartsPage(
        includeTrashed: Boolean,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveDao.SplitPartStatRow> =
        withDao { it.getSplitPartsPage(includeTrashed, hasCursor, lastId, lastChatId, limit) }

    override suspend fun getActiveFilesPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity> =
        withDao { it.getActiveFilesPage(hasCursor, lastId, lastChatId, limit) }

    override suspend fun getActiveFilesSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity? =
        withDao { it.getActiveFilesSafeSingleRow(hasCursor, lastId, lastChatId) }

    override suspend fun getTrashedItemsPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity> =
        withDao { it.getTrashedItemsPage(hasCursor, lastId, lastChatId, limit) }

    override suspend fun getTrashedItemsSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity? =
        withDao { it.getTrashedItemsSafeSingleRow(hasCursor, lastId, lastChatId) }

    override suspend fun getExpiredTrashedItemsPage(
        cutoffTimestamp: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity> =
        withDao { it.getExpiredTrashedItemsPage(cutoffTimestamp, hasCursor, lastId, lastChatId, limit) }

    override suspend fun getItemsInVirtualFolderPage(
        virtualParentId: String,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity> =
        withDao { it.getItemsInVirtualFolderPage(virtualParentId, hasCursor, lastId, lastChatId, limit) }

    override suspend fun getItemsInVirtualFolderSafeSingleRow(
        virtualParentId: String,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long
    ): DriveItemEntity? =
        withDao { it.getItemsInVirtualFolderSafeSingleRow(virtualParentId, hasCursor, lastId, lastChatId) }

    override suspend fun getItemsInChatRootPage(
        parentChatId: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long,
        limit: Int
    ): List<DriveItemEntity> =
        withDao { it.getItemsInChatRootPage(parentChatId, hasCursor, lastId, lastChatId, limit) }

    override suspend fun getItemsInChatRootSafeSingleRow(
        parentChatId: Long,
        hasCursor: Boolean,
        lastId: Long,
        lastChatId: Long
    ): DriveItemEntity? =
        withDao { it.getItemsInChatRootSafeSingleRow(parentChatId, hasCursor, lastId, lastChatId) }

    override suspend fun getStarredItemsPage(hasCursor: Boolean, lastId: Long, lastChatId: Long, limit: Int): List<DriveItemEntity> =
        withDao { it.getStarredItemsPage(hasCursor, lastId, lastChatId, limit) }

    override suspend fun getStarredItemsSafeSingleRow(hasCursor: Boolean, lastId: Long, lastChatId: Long): DriveItemEntity? =
        withDao { it.getStarredItemsSafeSingleRow(hasCursor, lastId, lastChatId) }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class SwitchableTransferDao(
    private val manager: AccountDatabaseManager
) : TransferDao {

    private fun daoFor(slotId: String): TransferDao =
        manager.getDatabase(slotId).transferDao()

    private inline fun <T> withDao(block: (TransferDao) -> T): T =
        manager.withActiveDatabase { db -> block(db.transferDao()) }

    override fun getAllTransfersFlow(): Flow<List<TransferEntity>> =
        manager.activeSlotId.flatMapLatest { slot -> daoFor(slot).getAllTransfersFlow() }

    override suspend fun getTransferByUniqueId(uniqueId: String): TransferEntity? =
        withDao { it.getTransferByUniqueId(uniqueId) }

    override suspend fun getTransferByFileId(fileId: Int): TransferEntity? =
        withDao { it.getTransferByFileId(fileId) }

    override suspend fun getTransferByLocalPath(path: String): TransferEntity? =
        withDao { it.getTransferByLocalPath(path) }

    override suspend fun insertTransfer(transfer: TransferEntity) =
        withDao { it.insertTransfer(transfer) }

    override suspend fun insertTransfers(transfers: List<TransferEntity>) =
        withDao { it.insertTransfers(transfers) }

    override suspend fun deleteTransfer(uniqueId: String) =
        withDao { it.deleteTransfer(uniqueId) }

    override suspend fun clearCompleted() =
        withDao { it.clearCompleted() }

    override suspend fun clearAll() =
        withDao { it.clearAll() }

    override suspend fun clearStaleDownloads() =
        withDao { it.clearStaleDownloads() }

    override suspend fun updateProgress(uniqueId: String, progress: Float, status: String, downloadedSize: Long) =
        withDao { it.updateProgress(uniqueId, progress, status, downloadedSize) }

    override suspend fun updateProgressOnly(uniqueId: String, progress: Float, status: String) =
        withDao { it.updateProgressOnly(uniqueId, progress, status) }

    override suspend fun updateProgressFull(uniqueId: String, progress: Float, status: String, size: Long) =
        withDao { it.updateProgressFull(uniqueId, progress, status, size) }

    override suspend fun updateUniqueId(oldUniqueId: String, newUniqueId: String) =
        withDao { it.updateUniqueId(oldUniqueId, newUniqueId) }

    override suspend fun updateFileId(uniqueId: String, fileId: Int) =
        withDao { it.updateFileId(uniqueId, fileId) }

    override suspend fun updateLocalPath(uniqueId: String, path: String) =
        withDao { it.updateLocalPath(uniqueId, path) }
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(accountDatabaseManager: AccountDatabaseManager): TeleDriveDatabase {
        return accountDatabaseManager.getDatabase()
    }

    @Provides
    @Singleton
    fun provideDriveDao(accountDatabaseManager: AccountDatabaseManager): DriveDao {
        return SwitchableDriveDao(accountDatabaseManager)
    }

    @Provides
    @Singleton
    fun provideTransferDao(accountDatabaseManager: AccountDatabaseManager): TransferDao {
        return SwitchableTransferDao(accountDatabaseManager)
    }

    @Provides
    @Singleton
    fun provideTelegramSendGate(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context
    ): com.awd.teledrive.data.repository.TelegramSendGate {
        return com.awd.teledrive.data.repository.TelegramSendGate(
            persistence = com.awd.teledrive.data.repository.SharedPreferencesSlotGatePersistence(context)
        )
    }
}
