package com.awd.teledrive.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [DriveItemEntity::class, TransferEntity::class], version = 8, exportSchema = true)
abstract class TeleDriveDatabase : RoomDatabase() {
    abstract fun driveDao(): DriveDao
    abstract fun transferDao(): TransferDao

    companion object {
        val SUPPORTED_MIGRATION_VERSIONS = 5..8

        val MIGRATION_6_7_INDEXES = listOf(
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_folder_lookup` ON `drive_items` (`parentChatId`, `virtualParentId`, `isTrashed`, `createdAt`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_type_trash_date` ON `drive_items` (`isFolder`, `isTrashed`, `createdAt`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_remote_uid` ON `drive_items` (`remoteUniqueId`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_thumb_uid` ON `drive_items` (`thumbnailRemoteUniqueId`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_virtual_id` ON `drive_items` (`virtualId`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_virtual_parent` ON `drive_items` (`virtualParentId`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_starred` ON `drive_items` (`isStarred`, `isTrashed`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_offline` ON `drive_items` (`isOffline`, `isTrashed`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_split_group` ON `drive_items` (`splitGroupId`, `parentChatId`)",
            "CREATE INDEX IF NOT EXISTS `idx_transfers_file_id` ON `transfers` (`fileId`)",
            "CREATE INDEX IF NOT EXISTS `idx_transfers_local_path` ON `transfers` (`localPath`)",
            "CREATE INDEX IF NOT EXISTS `idx_transfers_status` ON `transfers` (`status`)"
        )

        val MIGRATION_7_8_INDEXES = listOf(
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_virtual_browse` ON `drive_items` (`virtualParentId`, `isTrashed`, `isFolder`, `createdAt`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_chat_root_browse` ON `drive_items` (`parentChatId`, `isTrashed`, `virtualParentId`, `isFolder`, `createdAt`)",
            "CREATE INDEX IF NOT EXISTS `idx_drive_items_trash_date` ON `drive_items` (`isTrashed`, `trashedAt`)"
        )

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                try {
                    db.execSQL("ALTER TABLE drive_items ADD COLUMN isTrashed INTEGER NOT NULL DEFAULT 0")
                } catch (_: Exception) {}
                try {
                    db.execSQL("ALTER TABLE drive_items ADD COLUMN trashedAt INTEGER")
                } catch (_: Exception) {}
                try {
                    db.execSQL("ALTER TABLE drive_items ADD COLUMN isOffline INTEGER NOT NULL DEFAULT 0")
                } catch (_: Exception) {}
                try {
                    db.execSQL("ALTER TABLE drive_items ADD COLUMN offlinePath TEXT")
                } catch (_: Exception) {}
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_6_7_INDEXES.forEach { sql -> db.execSQL(sql) }
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_7_8_INDEXES.forEach { sql -> db.execSQL(sql) }
            }
        }
    }
}
